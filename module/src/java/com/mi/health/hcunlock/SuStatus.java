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

    /**
     * 手动同步历史数据：向 :device 守护线程的请求文件写入触发信号并等待结果。
     *
     * 触发文件位于应用私有目录（由宿主内的 ManualSync 守护线程监听），
     * 本进程以 root 身份写入（MIUI/HyperOS 上跨进程 IPC 全部被包可见性拦截，
     * root 直写是唯一可靠通道）。
     *
     * @param content 请求内容："1" = 常规同步（队列内最近 7 天）；
     *                "full" 或 "full:startSec:endSec" = 全量历史同步
     * @return 结果字符串："ok" / "fullok ..." / "err ..." / "timeout"；
     *         root 不可用时返回 null
     */
    public static String requestManualSync(String content) {
        if (content == null || content.isEmpty()) {
            content = "1";
        }
        if (content.indexOf('\'') >= 0 || content.indexOf('\n') >= 0) {
            content = "1";
        }
        String script =
                "D=/data/data/com.mi.health/files/hcunlock\n" +
                "mkdir -p $D 2>/dev/null\n" +
                "U=$(stat -c %u /data/data/com.mi.health 2>/dev/null)\n" +
                "G=$(stat -c %g /data/data/com.mi.health 2>/dev/null)\n" +
                "if [ -n \"$U\" ]; then chown $U:$G $D 2>/dev/null; fi\n" +
                "C=$(ls -Zd /data/data/com.mi.health/files 2>/dev/null | awk '{print $1}')\n" +
                "if [ ! -f $D/sync.req ]; then touch $D/sync.req; fi\n" +
                "echo '" + content + "' > $D/sync.req 2>/dev/null\n" +
                "if ! grep -q '" + content + "' $D/sync.req 2>/dev/null; then echo noroot; exit 0; fi\n" +
                "if [ -n \"$U\" ]; then chown $U:$G $D/sync.req 2>/dev/null; fi\n" +
                "if [ -n \"$C\" ]; then chcon \"$C\" $D/sync.req 2>/dev/null; fi\n" +
                "sleep 2\n" +
                "if [ -s $D/sync.resp ]; then cat $D/sync.resp; exit 0; fi\n" +
                "echo submitted";
        return exec(script);
    }

    /**
     * 读取最近一次手动同步进度：从 LSPosed 日志取最后一条
     * "[HCUnlock][ManualSync] batch done type=<type> to=<sec>"。
     * 返回 "progress <type> <sec>"；无进度或 root 不可用时返回 null。
     */
    public static String querySyncProgress() {
        String out = exec("ls -t /data/adb/lspd/log/verbose_*.log 2>/dev/null | head -1"
                + " | xargs grep -a 'ManualSync] batch done' 2>/dev/null | tail -1");
        if (out == null) {
            return null;
        }
        Matcher m = Pattern.compile("batch done type=(\\S+) to=(\\d+)").matcher(out);
        if (m.find()) {
            return "progress " + m.group(1) + " " + m.group(2);
        }
        return null;
    }

    /**
     * 读取最近一次手动同步结果（守护线程写入的 sync.resp 内容）。
     * @return 结果字符串；无结果或 root 不可用时返回 null
     */
    public static String readManualSyncResult() {
        String out = exec("cat /data/data/com.mi.health/files/hcunlock/sync.resp 2>/dev/null");
        if (out == null) {
            return null;
        }
        String line = out.trim();
        return line.isEmpty() ? null : line;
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
     */
    private static String exec(String cmd) {
        Process p = null;
        try {
            Log.i(LOG_TAG, "su exec: " + cmd);
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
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
