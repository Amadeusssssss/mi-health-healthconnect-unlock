package com.mi.health.hcunlock;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Process;

import java.util.ArrayList;
import java.util.List;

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
 *
 * 门控 3 —— HR 同步兼容（:device 进程；小米 3.58.0 两个确定性 bug 的兜底）：
 *   a) 2026-08-23 起手表侧 resting_heart_rate 的 value 由
 *      {"bpm":N,"time":T} 变为 {"bpm":N,"date_time":T}，而 HrSyncBiz 解析
 *      用的 HrItem 只有 @SerializedName("time")，date_time -> getTime()=0
 *      -> 样本 1970-01-01 -> HeartRateRecord 校验失败 ->
 *      "Time instant values must be within session interval" -> 整轮 daily
 *      同步中止（仅心率停止，步数/睡眠/卡路里正常）。
 *      -> Hook FitnessPersistUtils.fromJson()，解析 HrItem 前把
 *      "date_time": 改写为 "time":（版本兼容；只对 HrItem 生效）。
 *   b) BaseSyncBiz.syncAggregateAbleRecords 的范围映射 bug：30 分钟窗列表由
 *      未同步行生成，但实体查询取全窗口（含已同步行），且映射不处理窗间隙，
 *      间隙内的已同步行会落入下一个窗口 -> 越界样本 -> 同上异常。
 *      -> Hook HrSyncBiz.generateHealthConnectRecordByTimeRange()，构建记录前
 *      剔除时间落在 [start,end] 之外的实体（仅该窗口专用）。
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

    private HcUnlock() {
    }

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        final ClassLoader cl = lpparam.classLoader;
        sProcessName = lpparam.processName == null ? "unknown" : lpparam.processName;

        hookApplicationAttach(cl);
        hookMineUtilIsGlobalRegion(cl);
        hookRegionExtIsInland(cl);
        hookHealthConnectAuthed(cl);
        hookHrSyncCompatibility(cl);

        pingLoadedOnce();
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
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(HC_TAG + " failed to hook Application.attach: " + t);
        }
    }

    /**
     * 捕获 HC 授权判断：HealthConnectUtils.hasHealthConnectAuthed()（尽力而为）
     */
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

    /**
     * HR 同步兼容兜底（门控 3，见类注释）：
     *   a) FitnessPersistUtils.fromJson：HrItem 解析前把 "date_time": 改写为 "time":
     *      —— 兼容 2026-08-23 起手表侧 resting_heart_rate 的载荷格式变化；
     *   b) HrSyncBiz.generateHealthConnectRecordByTimeRange：构建心率记录前
     *      剔除时间不在 [start,end] 的实体（间隙已同步行混入导致越界样本）。
     */
    private static void hookHrSyncCompatibility(ClassLoader cl) {
        try {
            final Class<?> persistUtils = XposedHelpers.findClass(
                    "com.xiaomi.fit.fitness.persist.utils.FitnessPersistUtils", cl);
            XposedHelpers.findAndHookMethod(persistUtils, "fromJson", String.class, Class.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object value = param.args[0];
                            Object clazz = param.args[1];
                            if (!(value instanceof String) || !(clazz instanceof Class)) {
                                return;
                            }
                            String clazzName = ((Class<?>) clazz).getName();
                            if (!clazzName.endsWith(".HrItem")) {
                                return;
                            }
                            String json = (String) value;
                            if (json.contains("\"date_time\"")) {
                                param.args[0] = json.replace("\"date_time\":", "\"time\":");
                                XposedBridge.log(HC_TAG
                                        + " fromJson(HrItem) date_time -> time compat");
                            }
                        }
                    });
            XposedBridge.log(HC_TAG + " hooked FitnessPersistUtils.fromJson (HrItem date_time compat)");
        } catch (Throwable t) {
            XposedBridge.log(HC_TAG + " failed to hook FitnessPersistUtils.fromJson: " + t);
        }

        try {
            final Class<?> hrSyncBiz = XposedHelpers.findClass(
                    "com.xiaomi.fitness.repo.healthconnect.biz.daily.HrSyncBiz", cl);
            final Class<?> timeRange = XposedHelpers.findClass(
                    "com.xiaomi.fitness.repo.healthconnect.biz.daily.TimeRange", cl);
            XposedHelpers.findAndHookMethod(hrSyncBiz, "generateHealthConnectRecordByTimeRange",
                    timeRange, List.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            Object range = param.args[0];
                            Object entities = param.args[1];
                            if (!(entities instanceof List)) {
                                return;
                            }
                            long start = ((Number) XposedHelpers.callMethod(
                                    range, "getStartTimeStamp")).longValue();
                            long end = ((Number) XposedHelpers.callMethod(
                                    range, "getEndTimeStamp")).longValue();
                            List<?> src = (List<?>) entities;
                            List<Object> kept = new ArrayList<Object>(src.size());
                            int removed = 0;
                            for (Object e : src) {
                                boolean inWindow;
                                try {
                                    long t = ((Number) XposedHelpers.callMethod(
                                            e, "getTime")).longValue();
                                    inWindow = t >= start && t <= end;
                                } catch (Throwable ignored) {
                                    inWindow = true; // 拿不到时间字段就按原样保留
                                }
                                if (inWindow) {
                                    kept.add(e);
                                } else {
                                    removed++;
                                }
                            }
                            if (removed > 0) {
                                param.args[1] = kept;
                                XposedBridge.log(HC_TAG + " HrSyncBiz dropped "
                                        + removed + " out-of-window entities ["
                                        + start + "," + end + "]");
                            }
                        }
                    });
            XposedBridge.log(HC_TAG + " hooked HrSyncBiz#generateHealthConnectRecordByTimeRange");
        } catch (Throwable t) {
            XposedBridge.log(HC_TAG + " failed to hook HrSyncBiz: " + t);
        }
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