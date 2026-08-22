package com.mi.health.hcunlock;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Process;

import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.callbacks.XC_LoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 针对小米运动健康（com.mi.health）Health Connect 的两处区域门控做精确放行。
 *
 * 门控 1 —— 入口（主进程）：
 *   MineUtil.isGlobalRegion() 返回类加载时缓存的静态布尔值
 *   （= !RegionExtKt.isInland(...)），国行下恒为 false。
 *   数据管理页 AuthConfigListAdapter / AuthConfigListActivity 依赖该方法
 *   决定是否展示 “Health Connect” 条目。
 *   -> Hook 该方法，直接返回 true（仅影响“第三方数据管理”页，不影响其它任何逻辑）。
 *
 * 门控 2 —— 数据同步（:device 进程）：
 *   HealthConnectComponent$checkAndStartSync$1.invokeSuspend：
 *       if (isInland(...) || !isHealthConnectInstalled(...)) { log; return; }
 *   其中 isInland 是 com.xiaomi.fitness.login.export.RegionExtKt 的静态方法，
 *   全应用共有 81 处调用（服务器 URL、设备绑定、课程展示……），
 *   因此只对来自 HealthConnectComponent 调用栈的调用返回 false，
 *   其它调用完全保持原值，大陆服务器与国行设备逻辑不受影响。
 */
public final class HcUnlock {

    /** Health Connect 流程的调用方前缀（含 $checkAndStartSync$1 等内部类） */
    private static final String HC_CALLER_PREFIX =
            "com.xiaomi.fitness.repo.healthconnect.HealthConnectComponent";

    private static final String HC_TAG = "[HCUnlock]";

    /** 状态回传组件的完整组件名 */
    private static final String STATUS_RECEIVER_PKG = "com.mi.health.hcunlock";
    private static final String STATUS_RECEIVER_CLS =
            "com.mi.health.hcunlock.HookStatusReceiver";
    private static final String STATUS_SINK_CLS =
            "com.mi.health.hcunlock.StatusSinkActivity";

    /** 已捕获的宿主 App 上下文（用于跨进程回传） */
    private static Context sAppContext;

    /** 当前注入的进程名（用于状态展示） */
    private static String sProcessName;

    /** 防止重复回传 “loaded” 事件 */
    private static boolean sPingedLoaded = false;

    /** 最近一次 Health Connect 授权状态（null = 未知） */
    private static Boolean sHcAuthed;

    /** 全量同步批窗口钩子：动态挂到 Room DAO 实现类上（避免被混淆的类名问题） */
    private static final Set<String> sHookedDaoImpls = new HashSet<String>();

    private HcUnlock() {
    }

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        final ClassLoader cl = lpparam.classLoader;
        sProcessName = lpparam.processName == null ? "unknown" : lpparam.processName;

        hookApplicationAttach(cl);
        hookMineUtilIsGlobalRegion(cl);
        hookRegionExtIsInland(cl);
        hookHealthConnectAuthed(cl);
        hookHealthConnectSyncDao(cl);

        pingLoadedOnce();
        maybeStartManualSync(cl);
    }

    /**
     * 同步队列 DAO：全量历史同步时，把查询窗口覆盖为 ManualSync 的批窗口，
     * 突破 BaseSyncBiz 的 RECORD_MAX_LIFETIME=7 天限制。
     *
     * Room 生成的 DAO 实现类名可能被混淆，因此先在 FitnessDatabase_Impl 创建
     * DAO 的回调里拿到实现实例，再对实现类按方法名动态挂钩子（幂等）。
     */
    private static void hookHealthConnectSyncDao(ClassLoader cl) {
        try {
            final Class<?> fbImpl = XposedHelpers.findClass(
                    "com.xiaomi.fit.fitness.persist.db.FitnessDatabase_Impl", cl);
            XposedHelpers.findAndHookMethod(fbImpl, "healthConnectSyncDao",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            Object dao = param.getResult();
                            if (dao == null) {
                                return;
                            }
                            hookDaoImpl(dao.getClass());
                        }
                    });
            XposedBridge.log(HC_TAG + " hooked FitnessDatabase_Impl#healthConnectSyncDao()");
        } catch (Throwable t) {
            XposedBridge.log(HC_TAG + " failed to hook HealthConnectSyncDao: " + t);
        }
    }

    /** 对 DAO 实现类动态挂批窗口钩子（方法名匹配，幂等） */
    private static void hookDaoImpl(Class<?> impl) {
        if (!sHookedDaoImpls.add(impl.getName())) {
            return;
        }
        XC_MethodHook window = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                if (!ManualSync.isBatchActive()) {
                    return;
                }
                if (p.args.length >= 4 && p.args[2] instanceof Long && p.args[3] instanceof Long) {
                    p.args[2] = ManualSync.getBatchStart();
                    p.args[3] = ManualSync.getBatchEnd();
                }
            }
        };
        XposedBridge.hookAllMethods(impl, "getUnSyncedListByTimeRange", window);
        XposedBridge.hookAllMethods(impl, "getSyncedByTypeAndTimeRange", window);
        XposedBridge.log(HC_TAG + " hooked dao impl " + impl.getName()
                + " for full-window batch sync");
    }

    /**
     * 全量同步前调用：确保 DAO 实现类已被挂上批窗口钩子。
     * 通过触发各 BaseSyncBiz 的 lazy DAO 初始化来走到上面的 afterHookedMethod。
     */
    public static void ensureSyncDaosReady(ClassLoader cl) {
        try {
            Class<?> utils = XposedHelpers.findClass(
                    "com.xiaomi.fitness.repo.healthconnect.utils.HealthConnectSyncUtils", cl);
            Object inst = XposedHelpers.getStaticObjectField(utils, "INSTANCE");
            String[] getters = {"getHrBiz", "getStepBiz", "getSpo2Biz",
                    "getCalorieBiz", "getSleepBiz"};
            for (String getter : getters) {
                try {
                    Object biz = XposedHelpers.callMethod(inst, getter);
                    XposedHelpers.callMethod(biz, "getHealthConnectSyncDao");
                } catch (Throwable ignored) {
                    // 单个类型失败不影响其它
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 手动同步守护线程仅在 :device 进程启动（该进程承载 Health Connect 同步） */
    private static boolean isDeviceProcess() {
        return sProcessName != null && sProcessName.contains(":device");
    }

    /** 上下文就绪后启动手动同步监听线程（幂等，仅 :device） */
    private static void maybeStartManualSync(ClassLoader cl) {
        if (!isDeviceProcess()) {
            return;
        }
        Context ctx = getAppContext();
        if (ctx == null) {
            return;
        }
        ManualSync.start(ctx, cl);
    }

    /** 捕获宿主 App 上下文：Application.attach 回调中拿到 Context 用于跨进程回传 */
    private static void hookApplicationAttach(ClassLoader cl) {
        if (sAppContext != null) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (sAppContext == null && param.args[0] instanceof Context) {
                                sAppContext = (Context) param.args[0];
                                pingLoadedOnce();
                                maybeStartManualSync(cl);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(HC_TAG + " failed to hook Application.attach: " + t);
        }
    }

    /** 捕获 HC 授权判断：HealthConnectUtils.hasHealthConnectAuthed()（尽力而为） */
    private static void hookHealthConnectAuthed(ClassLoader cl) {
        String[] candidates = new String[]{
                "com.xiaomi.fitness.repo.healthconnect.HealthConnectUtils",
                "com.xiaomi.fitness.repo.healthconnect.util.HealthConnectUtils",
                "com.xiaomi.fitness.healthconnect.HealthConnectUtils",
                "com.mi.health.repo.healthconnect.HealthConnectUtils"
        };
        for (String cand : candidates) {
            try {
                Class<?> cls = XposedHelpers.findClass(cand, cl);
                XposedHelpers.findAndHookMethod(cls, "hasHealthConnectAuthed", Context.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                if (param.getResult() instanceof Boolean) {
                                    sHcAuthed = (Boolean) param.getResult();
                                    ping(STATUS_EVENT_AUTH);
                                }
                            }
                        });
                XposedBridge.log(HC_TAG + " hooked " + cand + "#hasHealthConnectAuthed()");
                return;
            } catch (Throwable ignored) {
                // 尝试下一个候选类
            }
        }
        XposedBridge.log(HC_TAG + " HealthConnectUtils#hasHealthConnectAuthed not found, "
                + "using permission-grant fallback");
    }

    /** 入口门控：MineUtil.isGlobalRegion() -> true */
    private static void hookMineUtilIsGlobalRegion(ClassLoader cl) {
        try {
            final Class<?> mineUtil = XposedHelpers.findClass(
                    "com.xiaomi.fitness.util.MineUtil", cl);
            XposedHelpers.findAndHookMethod(mineUtil, "isGlobalRegion",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            param.setResult(Boolean.TRUE);
                            XposedBridge.log(HC_TAG
                                    + " MineUtil.isGlobalRegion() -> true (Health Connect entry unlocked)");
                        }
                    });
            XposedBridge.log(HC_TAG + " hooked MineUtil.isGlobalRegion()");
        } catch (Throwable t) {
            XposedBridge.log(HC_TAG + " failed to hook MineUtil.isGlobalRegion(): " + t);
        }
    }

    /** 同步门控：仅 Health Connect 流程的 RegionExtKt.isInland() -> false */
    private static void hookRegionExtIsInland(ClassLoader cl) {
        try {
            final Class<?> regionExtKt = XposedHelpers.findClass(
                    "com.xiaomi.fitness.login.export.RegionExtKt", cl);
            final Class<?> regionManager = XposedHelpers.findClass(
                    "com.xiaomi.fitness.login.export.RegionManager", cl);
            XposedHelpers.findAndHookMethod(regionExtKt, "isInland", regionManager,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (calledFromHealthConnect()) {
                                param.setResult(Boolean.FALSE);
                                XposedBridge.log(HC_TAG
                                        + " RegionExtKt.isInland() -> false (Health Connect sync flow)");
                                ping(STATUS_EVENT_SYNC_FLOW);
                            }
                        }
                    });
            XposedBridge.log(HC_TAG + " hooked RegionExtKt.isInland()");
        } catch (Throwable t) {
            XposedBridge.log(HC_TAG + " failed to hook RegionExtKt.isInland(): " + t);
        }
    }

    /** 调用栈中是否来自 Health Connect 组件（checkAndStartSync 流程） */
    private static boolean calledFromHealthConnect() {
        for (StackTraceElement el : Thread.currentThread().getStackTrace()) {
            if (el.getClassName().startsWith(HC_CALLER_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    // ==================== 状态回传（伴生 Provider） ====================

    private static final String STATUS_EVENT_LOADED = "loaded";
    private static final String STATUS_EVENT_SYNC_FLOW = "sync_flow";
    private static final String STATUS_EVENT_AUTH = "auth";

    /** 获取宿主 App 上下文：优先缓存的 attach 上下文，兜底 ActivityThread.currentApplication() */
    private static Context getAppContext() {
        if (sAppContext != null) {
            return sAppContext;
        }
        try {
            Object app = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("android.app.ActivityThread", null),
                    "currentApplication");
            if (app instanceof Context) {
                sAppContext = (Context) app;
                return sAppContext;
            }
        } catch (Throwable ignored) {
            // 尚未初始化，稍后重试
        }
        return null;
    }

    /** 回传一次 “模块已加载” 事件 */
    private static void pingLoadedOnce() {
        if (sPingedLoaded || getAppContext() == null) {
            return;
        }
        sPingedLoaded = true;
        ping(STATUS_EVENT_LOADED);
    }

    /** 通过显式启动模块内 StatusSinkActivity 上报状态（包可见性豁免；广播兜底） */
    private static void ping(String event) {
        try {
            Context ctx = getAppContext();
            if (ctx == null) {
                XposedBridge.log(HC_TAG + " ping(" + event + ") skipped: no app context yet");
                return;
            }
            int[] gt = countGrantedHcPerms();
            boolean authed = sHcAuthed != null ? sHcAuthed : gt[0] > 0;
            boolean known = sHcAuthed != null || gt[1] > 0;
            Intent intent = new Intent(HookStatusReceiver.ACTION_PING);
            intent.setComponent(new ComponentName(STATUS_RECEIVER_PKG, STATUS_SINK_CLS));
            intent.putExtra(HookStatusReceiver.EXTRA_EVENT, event);
            intent.putExtra(HookStatusReceiver.EXTRA_PROCESS, sProcessName);
            intent.putExtra(HookStatusReceiver.EXTRA_AUTH_KNOWN, known);
            intent.putExtra(HookStatusReceiver.EXTRA_AUTH, authed);
            intent.putExtra(HookStatusReceiver.EXTRA_GRANTED, gt[0]);
            intent.putExtra(HookStatusReceiver.EXTRA_TOTAL, gt[1]);
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
                ctx.startActivity(intent);
            } catch (Throwable t) {
                // 活动启动受限时退回显式广播
                intent.setComponent(new ComponentName(STATUS_RECEIVER_PKG, STATUS_RECEIVER_CLS));
                ctx.sendBroadcast(intent);
            }
            XposedBridge.log(HC_TAG + " status ping(" + event + ") sent"
                    + " auth=" + authed + " (" + gt[0] + "/" + gt[1] + ")");
        } catch (Throwable t) {
            XposedBridge.log(HC_TAG + " status ping(" + event + ") failed: " + t);
        }
    }

    /** 枚举 com.mi.health 声明的 android.permission.health.* 权限并统计已授权数量 */
    private static int[] countGrantedHcPerms() {
        try {
            PackageInfo pi = sAppContext.getPackageManager().getPackageInfo(
                    sAppContext.getPackageName(), PackageManager.GET_PERMISSIONS);
            if (pi == null || pi.requestedPermissions == null) {
                return new int[]{0, 0};
            }
            int granted = 0;
            int total = 0;
            for (String perm : pi.requestedPermissions) {
                if (perm != null && perm.startsWith("android.permission.health.")) {
                    total++;
                    if (sAppContext.checkPermission(perm, Process.myPid(), Process.myUid())
                            == PackageManager.PERMISSION_GRANTED) {
                        granted++;
                    }
                }
            }
            return new int[]{granted, total};
        } catch (Throwable t) {
            return new int[]{0, 0};
        }
    }
}