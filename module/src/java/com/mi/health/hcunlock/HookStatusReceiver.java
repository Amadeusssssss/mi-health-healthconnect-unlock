package com.mi.health.hcunlock;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 状态回传接收器（companion receiver 模式）。
 *
 * 钩子运行在 com.mi.health 进程中，受 Android 11+ 包可见性限制，
 * 无法通过 ContentProvider 跨进程调用模块（Unknown authority）。
 * 显式组件广播不受包可见性限制：钩子发送指向本接收器的显式广播，
 * 系统会拉起模块进程，在 {link HcStatus} 中持久化状态。
 */
public class HookStatusReceiver extends BroadcastReceiver {

    public static final String ACTION_PING =
            "com.mi.health.hcunlock.PING";

    public static final String EXTRA_EVENT = "event";
    public static final String EXTRA_PROCESS = "process";

    public static final String EXTRA_AUTH_KNOWN = "hc_authed_known";
    public static final String EXTRA_AUTH = "hc_authed";
    public static final String EXTRA_GRANTED = "hc_granted";
    public static final String EXTRA_TOTAL = "hc_total";

    /** 与 HcUnlock 保持一致的返回码常量（事件名） */
    public static final String EVENT_LOADED = "loaded";
    public static final String EVENT_SYNC_FLOW = "sync_flow";
    public static final String EVENT_AUTH = "auth";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_PING.equals(intent.getAction())) {
            return;
        }
        String event = intent.getStringExtra(EXTRA_EVENT);
        String process = intent.getStringExtra(EXTRA_PROCESS);

        boolean known = intent.getBooleanExtra(EXTRA_AUTH_KNOWN, false);
        boolean authed = intent.getBooleanExtra(EXTRA_AUTH, false);
        int granted = intent.getIntExtra(EXTRA_GRANTED, 0);
        int total = intent.getIntExtra(EXTRA_TOTAL, 0);

        if (EVENT_LOADED.equals(event)) {
            HcStatus.recordLoaded(context, process);
        } else if (EVENT_SYNC_FLOW.equals(event)) {
            HcStatus.recordSyncFlow(context, process);
        } else if (EVENT_AUTH.equals(event)) {
            HcStatus.recordAuthCheck(context);
        }
        HcStatus.updateAuth(context, known, authed, granted, total);
    }
}
