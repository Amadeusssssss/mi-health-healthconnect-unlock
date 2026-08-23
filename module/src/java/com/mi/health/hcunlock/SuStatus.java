package com.mi.health.hcunlock;

import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通过 KernelSU root 直接查询宿主状态（不依赖跨进程 IPC）。
 *
 * MIUI/HyperOS 上 com.mi.health 受包可见性限制，无法调用模块的
 * Provider / 广播 / Activity（全部被系统拦截）；而设备拥有 KernelSU，
 * 本类以 root 身份执行 dumpsys / logcat 读取真实状态：
 *   - HC 授权状态：dumpsys package com.mi.health 中 health.* 权限 granted
 *   - Hook 加载状态：logcat 中 [HCUnlock] loading in process 记录
 */
public final class SuStatus {

    private static final Pattern HC_PERM =
            Pattern.compile("android\\.permission\\.health\\.[A-Za-z0-9_]+: granted=(true|false)");

    /** UI 侧日志 tag（logcat 过滤用） */
    private static final String LOG_TAG = "HCUnlockUI";

    private SuStatus() {
    }

    /** 返回 {已授权数, 声明总数}；root 不可用或解析失败返回 null */
    public static int[] queryHcPerms() {
        String out = exec("dumpsys package com.mi.health");
        if (out == null) {
            return null;
        }
        int granted = 0;
        int total = 0;
        Matcher m = HC_PERM.matcher(out);
        while (m.find()) {
            total++;
            if ("true".equals(m.group(1))) {
                granted++;
            }
        }
        return total == 0 ? null : new int[]{granted, total};
    }

    /** 返回最近一次模块加载的进程名；未检测到返回 null */
    public static String queryHookProcess() {
        // 优先读 LSPosed 日志文件（root 可读、不受 logcat 滚动影响）
        String out = exec("ls -t /data/adb/lspd/log/verbose_*.log 2>/dev/null | head -1"
                + " | xargs grep -a 'HCUnlock] loading in process' 2>/dev/null | tail -1");
        if (out == null || out.trim().isEmpty()) {
            out = exec("logcat -d -t 4000 | grep 'HCUnlock] loading in process' | tail -1");
        }
        return parseProcess(out);
    }

    /** 返回 LSPosed 日志中 HC 同步放行（isInland -> false）的触发次数；失败返回 -1 */
    public static int querySyncCount() {
        String out = exec("ls -t /data/adb/lspd/log/verbose_*.log 2>/dev/null | head -1"
                + " | xargs grep -a -c 'RegionExtKt.isInland() -> false' 2>/dev/null");
        if (out == null || out.trim().isEmpty()) {
            return -1;
        }
        try {
            return Integer.parseInt(out.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String parseProcess(String out) {
        if (out == null) {
            return null;
        }
        String line = out.trim();
        int i = line.lastIndexOf("loading in process: ");
        if (i >= 0) {
            String proc = line.substring(i + "loading in process: ".length()).trim();
            return proc.isEmpty() ? null : proc;
        }
        return null;
    }

    /**
     * 执行 su -c cmd；退出码 0 返回 stdout，否则返回 null。
     * 带 20s 超时（KernelSU 未授权时避免提示等待导致界面无反馈）与详细日志。
     * 供 MiDbReader / BodyCompositionSync 等 root 数据通道复用（v1.3.0）。
     */
    public static String execRoot(String cmd) {
        return execRoot(cmd, null);
    }

    /**
     * 执行 su -c cmd（v1.3.1 真机适配）。
     *
     * 背景：应用进程（untrusted_app 域）通过 su 得到的 root 进程会继承调用者的
     * mount namespace，其中 /data/data 仅可见本应用 —— 无法看到 com.mi.health
     * 的数据库目录。KernelSU/SukiSU 的 su 支持 -M（mount-master）在全局
     * mount namespace 执行，故优先尝试 -M；不支持时（Magisk 等）回退普通 su。
     *
     * @param cmd      需要以 root 执行的命令
     * @param extraLog 附加到日志的说明（可空）
     */
    public static String execRoot(String cmd, String extraLog) {
        if (sUseMountMaster == null) {
            // 探测一次 -M 支持（幂等；结果缓存）
            String probe = execWithArgs(new String[]{"su", "-M", "-c", "id"}, "probe -M");
            sUseMountMaster = Boolean.valueOf(probe != null);
            Log.i(LOG_TAG, "su -M supported: " + sUseMountMaster);
        }
        if (sUseMountMaster) {
            return execWithArgs(new String[]{"su", "-M", "-c", cmd},
                    extraLog != null ? extraLog : cmd);
        }
        return execWithArgs(new String[]{"su", "-c", cmd},
                extraLog != null ? extraLog : cmd);
    }

    private static volatile Boolean sUseMountMaster = null;

    private static String exec(String cmd) {
        return execWithArgs(new String[]{"su", "-c", cmd}, cmd);
    }

    private static String execWithArgs(String[] argv, String logCmd) {
        Process p = null;
        try {
            Log.i(LOG_TAG, "su exec: " + logCmd);
            p = Runtime.getRuntime().exec(argv);
            final Process proc = p;
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread to = new Thread(new Runnable() {
                @Override
                public void run() {
                    pipe(proc.getInputStream(), out);
                }
            }, "su-out");
            Thread te = new Thread(new Runnable() {
                @Override
                public void run() {
                    pipe(proc.getErrorStream(), err);
                }
            }, "su-err");
            to.start();
            te.start();
            boolean done = p.waitFor(20, TimeUnit.SECONDS);
            to.join(1000);
            te.join(1000);
            int code = p.exitValue();
            Log.i(LOG_TAG, "su done code=" + code + " out=" + out.toString().trim());
            if (err.size() > 0) {
                Log.w(LOG_TAG, "su stderr: " + err.toString().trim());
            }
            return done && code == 0 ? out.toString("UTF-8") : null;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "su exec failed: " + t);
            return null;
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void pipe(InputStream in, ByteArrayOutputStream sink) {
        byte[] buf = new byte[4096];
        int n;
        try {
            while ((n = in.read(buf)) >= 0) {
                sink.write(buf, 0, n);
            }
        } catch (Throwable ignored) {
        }
    }
}
