package com.mi.health.hcunlock;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 状态存储（模块自身进程内）。
 *
 * 钩子运行在 com.mi.health 进程中，通过显式广播把事件投递到本模块的
 * {@link HookStatusReceiver}，由它在模块进程内写入 SharedPreferences，
 * UI（MainActivity）读取同一份状态。
 */
public final class HcStatus {

    /** 状态文件名（与 MainActivity 共用） */
    public static final String PREFS_NAME = "hcunlock_status";

    /** 同步事件节流间隔（毫秒），避免高频刷写 */
    private static final long SYNC_THROTTLE_MS = 60_000L;
    private static final long AUTH_WRITE_THROTTLE_MS = 60_000L;

    private HcStatus() {
    }

    public static void recordLoaded(Context ctx, String processName) {
        long now = System.currentTimeMillis();
        prefs(ctx).edit()
                .putBoolean("hook_loaded", true)
                .putLong("last_loaded", now)
                .putString("last_loaded_proc",
                        processName != null ? processName : "unknown")
                .putLong("last_event", now)
                .apply();
    }

    public static void recordSyncFlow(Context ctx, String processName) {
        long now = System.currentTimeMillis();
        SharedPreferences sp = prefs(ctx);
        long last = sp.getLong("last_sync_flow", 0L);
        if (now - last < SYNC_THROTTLE_MS) {
            return; // 节流
        }
        sp.edit()
                .putBoolean("sync_flow_triggered", true)
                .putLong("last_sync_flow", now)
                .putInt("sync_flow_count",
                        sp.getInt("sync_flow_count", 0) + 1)
                .putString("last_sync_proc",
                        processName != null ? processName : "unknown")
                .putLong("last_event", now)
                .apply();
    }

    public static void recordAuthCheck(Context ctx) {
        prefs(ctx).edit()
                .putLong("last_auth_check", System.currentTimeMillis())
                .apply();
    }

    /** 写入 HC 授权状态（状态变化时立即写，未变化时最多 60 秒写一次） */
    public static void updateAuth(Context ctx, boolean known, boolean authed,
                                  int granted, int total) {
        long now = System.currentTimeMillis();
        SharedPreferences sp = prefs(ctx);
        boolean changed = !known || authed != sp.getBoolean("hc_authed", false)
                || granted != sp.getInt("hc_granted", 0)
                || total != sp.getInt("hc_total", 0);
        if (changed || now - sp.getLong("last_auth_write", 0L) > AUTH_WRITE_THROTTLE_MS) {
            sp.edit()
                    .putBoolean("hc_authed_known", known)
                    .putBoolean("hc_authed", authed)
                    .putInt("hc_granted", granted)
                    .putInt("hc_total", total)
                    .putLong("last_auth_write", now)
                    .apply();
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
