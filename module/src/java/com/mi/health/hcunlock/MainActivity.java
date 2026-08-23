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
import android.widget.CompoundButton;
import android.widget.Switch;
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
    private TextView tvHint;
    private View btnSyncBody;
    private Switch switchAutoSync;
    private TextView tvBodyPercent;
    private TextView tvBodyStatus;

    /** 自动同步轮询线程（界面在前台时运行） */
    private volatile boolean autoSyncRunning = false;
    private Thread autoSyncThread;
    private static final long AUTO_SYNC_INTERVAL_MS = 30_000L;

    private static volatile MainActivity sActivityRef = null;


    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        sActivityRef = this;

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
        tvHint = findViewById(R.id.tv_hint);
        btnSyncBody = findViewById(R.id.btn_sync_body);
        switchAutoSync = findViewById(R.id.switch_auto_sync);
        tvBodyPercent = findViewById(R.id.tv_body_percent);
        tvBodyStatus = findViewById(R.id.tv_body_status);

        View btnOpenHc = findViewById(R.id.btn_open_hc);
        View btnOpenFitness = findViewById(R.id.btn_open_fitness);
        View btnRetest = findViewById(R.id.btn_retest);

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
        btnSyncBody.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startBodySync(true);
            }
        });
        switchAutoSync.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                getSharedPreferences(BodyCompositionSync.PREFS, MODE_PRIVATE).edit()
                        .putBoolean(BodyCompositionSync.KEY_AUTO_SYNC, isChecked).apply();
                if (isChecked) {
                    startAutoSyncLoop();
                } else {
                    stopAutoSyncLoop();
                }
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

        boolean auto = getSharedPreferences(BodyCompositionSync.PREFS, MODE_PRIVATE)
                .getBoolean(BodyCompositionSync.KEY_AUTO_SYNC, true);
        switchAutoSync.setChecked(auto);

        refreshStatus();
    }

    // ==================== 身体数据同步（v1.3.0） ====================

    /** 手动/自动同步入口：full=true 全量历史，false 增量 */
    private void startBodySync(final boolean full) {
        Log.i(TAG, "body sync triggered full=" + full);
        btnSyncBody.setEnabled(false);
        tvBodyPercent.setText("0%");
        setBodyStatus(full ? "手动全量同步开始…" : "增量同步开始…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (full) {
                    BodyCompositionSync.syncAll(getApplicationContext(), bodyListener(full));
                } else {
                    BodyCompositionSync.syncIncremental(getApplicationContext(), bodyListener(full));
                }
            }
        }, "HCUnlock-BodySync").start();
    }

    /** @param showToast 手动同步时 true（自动轮询静默，避免每 30s 弹窗） */
    private BodyCompositionSync.ProgressListener bodyListener(final boolean showToast) {
        return new BodyCompositionSync.ProgressListener() {
            @Override
            public void onProgress(final int done, final int total, final String label) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (total > 0) {
                            double pct = done * 100.0 / total;
                            tvBodyPercent.setText(formatPct(pct));
                        }
                        if (label != null && !label.isEmpty()) {
                            setBodyStatus(label);
                        }
                    }
                });
            }

            @Override
            public void onDone(final boolean ok, final String msg) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        btnSyncBody.setEnabled(true);
                        tvBodyPercent.setText(formatPct(ok ? 100.0 : 0.0));
                        setBodyStatus(msg);
                        if (showToast) {
                            Toast.makeText(MainActivity.this,
                                    ok ? R.string.body_sync_ok_marker : R.string.body_sync_err_marker,
                                    Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        };
    }

    /** 只展示最新一条状态（单行、超长省略），不堆叠历史日志 */
    private void setBodyStatus(String text) {
        if (text == null || text.isEmpty()) {
            tvBodyStatus.setText(R.string.body_sync_idle);
            return;
        }
        tvBodyStatus.setText(text);
    }

    /** 自动同步轮询：界面在前台且开关开启时每 30s 检查一次新数据 */
    private void startAutoSyncLoop() {
        if (autoSyncRunning) {
            return;
        }
        if (!switchAutoSync.isChecked()) {
            return;
        }
        autoSyncRunning = true;
        autoSyncThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (autoSyncRunning) {
                    try {
                        Thread.sleep(AUTO_SYNC_INTERVAL_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (!autoSyncRunning) {
                        return;
                    }
                    if (BodyCompositionSync.isBusy()) {
                        continue;
                    }
                    try {
                        BodyCompositionSync.syncIncremental(getApplicationContext(),
                                bodyListener(false));
                    } catch (Throwable t) {
                        Log.w(TAG, "auto sync failed: " + t);
                    }
                }
            }
        }, "HCUnlock-AutoSync");
        autoSyncThread.setDaemon(true);
        autoSyncThread.start();
        Log.i(TAG, "auto sync loop started");
    }

    private void stopAutoSyncLoop() {
        autoSyncRunning = false;
        Thread t = autoSyncThread;
        if (t != null) {
            t.interrupt();
            autoSyncThread = null;
        }
        Log.i(TAG, "auto sync loop stopped");
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从其它应用返回时自动刷新（例如打开过小米运动健康后）
        refreshStatus();
        // 开启自动同步时：进入界面立即增量同步一次（覆盖打开 App 期间的上秤数据）
        if (switchAutoSync.isChecked() && !BodyCompositionSync.isBusy()) {
            startAutoSyncLoop();
            startBodySync(false);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopAutoSyncLoop();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (sActivityRef == this) {
            sActivityRef = null;
        }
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
                if (perms == null && proc == null && syncCount < 0) {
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
    }

    /**
     * 百分比智能格式化（最多两位小数、去尾零）：
     * 14.00 -> 14，14.50 -> 14.5，14.55 -> 14.55
     */
    private static String formatPct(double pct) {
        // 防呆：<100 的值不允许四舍五入成 100%（如 99.995 -> 100）
        if (pct > 0 && pct < 100.0 && Math.round(pct) >= 100) {
            pct = Math.floor(pct * 100.0) / 100.0;
        }
        if (pct == Math.floor(pct) && !Double.isInfinite(pct)) {
            return String.valueOf((long) pct) + "%";
        }
        String s = String.format(Locale.US, "%.2f", pct);
        // 去尾零与孤立小数点：14.50 -> 14.5
        s = s.replaceAll("0+$", "");
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return s + "%";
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
