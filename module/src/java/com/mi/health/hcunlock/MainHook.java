package com.mi.health.hcunlock;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed 模块入口。
 *
 * 目标应用：小米运动健康（com.mi.health）
 *
 * 原理（逆向自 56.x 国行版）：
 *  1. 入口门控（主进程）：数据管理页 AuthConfigListAdapter 仅当
 *     MineUtil.isGlobalRegion() 为 true 时才展示 “Health Connect” 入口；
 *  2. 同步门控（:device 进程）：HealthConnectComponent$checkAndStartSync$1
 *     中 if (isInland(...)) 直接跳过 HC 数据同步。
 *
 * 本模块不改动区域设置，仅在这两处门控放行，大陆服务器与国行设备连接不受影响。
 */
public class MainHook implements IXposedHookLoadPackage {

    public static final String TARGET_PACKAGE = "com.mi.health";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }
        de.robv.android.xposed.XposedBridge.log("[HCUnlock] loading in process: " + lpparam.processName);
        HcUnlock.install(lpparam);
    }
}