package com.mi.health.hcunlock;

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

    private HcUnlock() {
    }

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        final ClassLoader cl = lpparam.classLoader;

        hookMineUtilIsGlobalRegion(cl);
        hookRegionExtIsInland(cl);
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
}