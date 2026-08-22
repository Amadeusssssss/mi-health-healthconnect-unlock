package com.mi.health.hcunlock;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.Toolbar;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * HCUnlock 配套界面（Material Design）。
 *
 * 展示 Hook 生效状态：模块注入 com.mi.health 时，钩子代码会通过
 * {@link HookStatusProvider}（content:// 跨进程回传）记录状态，
 * 本界面读取同一份 SharedPreferences 进行展示。
 *
 * 提供“打开 Health Connect / 打开小米运动健康”快捷按钮。
 */
public class MainActivity extends Activity {

    /** 与 HookStatusProvider 共用的状态文件名 */
    public static final String PREFS_NAME = "hcunlock_status";

    private static final String TAG = "HCUnlockUI";

    private static final String HC_PKG = "com.google.android.apps.healthdata";
    private static final String FITNESS_PKG = "com.mi.health";

    private TextView statusPill;
    private TextView tvLastTime;
    private TextView tvProc;
    private TextView tvPerm;
    private TextView tvSync;
    private TextView tvSyncProgress;
    private TextView tvHint;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        Toolbar toolbar = findViewById(R.id.toolbar);
        setActionBar(toolbar);
        if (getActionBar() != null) {
            getActionBar().setTitle(R.string.app_name);
        }

        statusPill = findViewById(R.id.status_pill);
        tvLastTime = findViewById(R.id.tv_last_time);
        tvProc = findViewById(R.id.tv_proc);
        tvPerm = findViewById(R.id.tv_perm);
        tvSync = findViewById(R.id.tv_sync);
        tvSyncProgress = findViewById(R.id.tv_sync_progress);
        tvHint = findViewById(R.id.tv_hint);

        View btnOpenHc = findViewById(R.id.btn_open_hc);
        View btnOpenFitness = findViewById(R.id.btn_open_fitness);
        View btnSyncHistory = findViewById(R.id.btn_sync_history);
        Button btnRetest = findViewById(R.id.btn_retest);

        btnOpenHc.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openHealthConnect();
            }
        });
        btnOpenFitness.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                launchApp(FITNESS_PKG);
            }
        });
        btnSyncHistory.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerManualSync();
            }
        });
        btnRetest.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refreshStatus();
                Toast.makeText(MainActivity.this, R.string.toast_refresh,
                        Toast.LENGTH_SHORT).show();
            }
        });

        refreshStatus();
    }

    /** 全量历史同步：root 写入 full 请求 -> :device 守护线程镜像入队并分批回填 */
    private void triggerManualSync() {
        Log.i(TAG, "manual sync button clicked");
        final Toast busy = Toast.makeText(this, R.string.toast_sync_working,
                Toast.LENGTH_SHORT);
        busy.show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String r = SuStatus.requestManualSync("full");
                Log.i(TAG, "manual sync request result: " + r);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        busy.cancel();
                        interpretSyncResult(r);
                    }
                });
            }
        }).start();
    }

    private void interpretSyncResult(String r) {
        if (r == null) {
            Toast.makeText(this, R.string.toast_sync_no_root, Toast.LENGTH_SHORT).show();
            return;
        }
        if (r.startsWith("ok") || r.startsWith("started") || r.startsWith("submitted")) {
            Toast.makeText(this, R.string.toast_sync_ok, Toast.LENGTH_SHORT).show();
        } else if (r.startsWith("err")) {
            Toast.makeText(this, R.string.toast_sync_err, Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, R.string.toast_sync_timeout, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从其它应用返回时自动刷新（例如打开过小米运动健康后）
        refreshStatus();
    }

    /** 读取 SharedPreferences（钩子/接收器回传）的状态 */
    private Status readPrefsStatus() {
        SharedPreferences sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        Status s = new Status();
        s.authKnown = sp.getBoolean("hc_authed_known", false);
        s.authed = sp.getBoolean("hc_authed", false);
        s.granted = sp.getInt("hc_granted", 0);
        s.total = sp.getInt("hc_total", 0);
        long lastLoaded = sp.getLong("last_loaded", 0L);
        long lastSync = sp.getLong("last_sync_flow", 0L);
        s.lastActive = Math.max(lastLoaded, lastSync);
        s.proc = sp.getString("last_loaded_proc", null);
        s.syncCount = sp.getInt("sync_flow_count", 0);
        return s;
    }

    /** 刷新状态：先按 Prefs 渲染，再用 root 实时查询兜底（MIUI 下唯一可靠通道） */
    private void refreshStatus() {
        applyStatus(readPrefsStatus());
        new Thread(new Runnable() {
            @Override
            public void run() {
                final int[] perms = SuStatus.queryHcPerms();
                final String proc = SuStatus.queryHookProcess();
                final int syncCount = SuStatus.querySyncCount();
                final String syncProg = SuStatus.querySyncProgress();
                if (perms == null && proc == null && syncCount < 0 && syncProg == null) {
                    return;
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Status s = readPrefsStatus();
                        if (perms != null) {
                            s.authKnown = true;
                            s.authed = perms[0] > 0;
                            s.granted = perms[0];
                            s.total = perms[1];
                        }
                        if (proc != null) {
                            s.proc = proc;
                            if (s.lastActive == 0L) {
                                s.lastActive = System.currentTimeMillis();
                            }
                        }
                        if (syncCount > s.syncCount) {
                            s.syncCount = syncCount;
                        }
                        if (syncProg != null) {
                            s.syncProg = syncProg;
                        }
                        applyStatus(s);
                        // 持久化，之后即使无 root 也能展示
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                                .putBoolean("hc_authed_known", s.authKnown)
                                .putBoolean("hc_authed", s.authed)
                                .putInt("hc_granted", s.granted)
                                .putInt("hc_total", s.total)
                                .putString("last_loaded_proc", s.proc)
                                .putInt("sync_flow_count", s.syncCount)
                                .apply();
                    }
                });
            }
        }).start();
    }

    private void applyStatus(Status s) {
        if (!s.authKnown) {
            statusPill.setText(R.string.status_inactive);
            statusPill.setBackgroundResource(R.drawable.bg_chip_gray);
            tvHint.setText(R.string.hint_inactive);
        } else if (s.authed) {
            statusPill.setText(R.string.status_active);
            statusPill.setBackgroundResource(R.drawable.bg_chip_green);
            tvHint.setText(R.string.hint_authorized);
        } else {
            statusPill.setText(R.string.status_unauthorized);
            statusPill.setBackgroundResource(R.drawable.bg_chip_orange);
            tvHint.setText(R.string.hint_unauthorized);
        }

        tvLastTime.setText(s.lastActive > 0 ? formatTime(s.lastActive) : "-");
        tvProc.setText(s.proc != null ? s.proc : "-");
        tvPerm.setText(s.total > 0
                ? String.format(Locale.getDefault(), "%d/%d 项", s.granted, s.total)
                : "-");
        tvSync.setText(s.syncCount > 0
                ? String.format(Locale.getDefault(), "%d 次", s.syncCount)
                : getString(R.string.sync_none));
        tvSyncProgress.setText(formatProgress(s.syncProg));
    }

    /** 解析守护线程写入的 sync.resp：progress <type> <sec> / started / fullok / err */
    private String formatProgress(String raw) {
        if (raw == null) {
            return "-";
        }
        String s = raw.trim();
        if (s.startsWith("progress")) {
            String[] p = s.split(" +");
            if (p.length >= 3) {
                try {
                    long sec = Long.parseLong(p[2]);
                    return p[1] + " 至 "
                            + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                            .format(new Date(sec * 1000L));
                } catch (Exception ignored) {
                }
            }
            return getString(R.string.sync_in_progress);
        }
        if (s.startsWith("fullok") || s.startsWith("ok")) {
            return getString(R.string.sync_done);
        }
        if (s.startsWith("started")) {
            return getString(R.string.sync_in_progress);
        }
        if (s.startsWith("err")) {
            return getString(R.string.sync_failed);
        }
        return "-";
    }

    /** UI 状态数据 */
    private static final class Status {
        boolean authKnown;
        boolean authed;
        int granted;
        int total;
        long lastActive;
        String proc;
        int syncCount;
        String syncProg;
    }

    private static String formatTime(long millis) {
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
                .format(new Date(millis));
    }

    /** 打开 Health Connect 应用（优先启动器入口，其次已知组件，最后 Play 商店） */
    private void openHealthConnect() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(HC_PKG);
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(launch);
            return;
        }
        String[] fallback = new String[]{
                "com.google.android.apps.healthdata.HealthConnectActivity",
                "com.google.android.apps.healthdata.healthconnect.HealthConnectActivity",
                "com.google.android.apps.healthdata.settings.SettingsActivity"
        };
        for (String cls : fallback) {
            try {
                startActivity(new Intent().setComponent(
                        new ComponentName(HC_PKG, cls))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            } catch (Exception ignored) {
                // 尝试下一个组件
            }
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=" + HC_PKG)));
        } catch (Exception ignored) {
            Toast.makeText(this, R.string.toast_hc_missing, Toast.LENGTH_SHORT).show();
        }
    }

    /** 打开其它应用（如小米运动健康） */
    private void launchApp(String pkg) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(launch);
        } else {
            Toast.makeText(this, "未找到应用: " + pkg, Toast.LENGTH_SHORT).show();
        }
    }
}
