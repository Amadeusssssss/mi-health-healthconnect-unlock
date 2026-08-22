package com.mi.health.hcunlock;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * 状态接收 Activity（companion sink）。
 *
 * 宿主 com.mi.health 受包可见性限制无法调用模块 Provider，显式广播在
 * 部分 MIUI/HyperOS 环境可能被广播白名单拦截；而“显式启动 Activity”
 * 是 Android 官方豁免包可见性的方式（文档明确允许）。宿主用
 * FLAG_ACTIVITY_NEW_TASK 显式启动本 Activity，本 Activity 写入状态后立刻
 * finish()，对用户不可见（透明主题 + excludeFromRecents + noHistory）。
 */
public class StatusSinkActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            Intent i = getIntent();
            String event = i.getStringExtra(HookStatusReceiver.EXTRA_EVENT);
            String process = i.getStringExtra(HookStatusReceiver.EXTRA_PROCESS);
            boolean known = i.getBooleanExtra(HookStatusReceiver.EXTRA_AUTH_KNOWN, false);
            boolean authed = i.getBooleanExtra(HookStatusReceiver.EXTRA_AUTH, false);
            int granted = i.getIntExtra(HookStatusReceiver.EXTRA_GRANTED, 0);
            int total = i.getIntExtra(HookStatusReceiver.EXTRA_TOTAL, 0);

            if (HookStatusReceiver.EVENT_LOADED.equals(event)) {
                HcStatus.recordLoaded(this, process);
            } else if (HookStatusReceiver.EVENT_SYNC_FLOW.equals(event)) {
                HcStatus.recordSyncFlow(this, process);
            } else if (HookStatusReceiver.EVENT_AUTH.equals(event)) {
                HcStatus.recordAuthCheck(this);
            }
            HcStatus.updateAuth(this, known, authed, granted, total);
        } catch (Throwable ignored) {
            // 状态写入失败不影响宿主
        } finally {
            finish();
        }
    }
}
