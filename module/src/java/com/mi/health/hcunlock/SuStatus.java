package com.mi.health.hcunlock;

import java.io.BufferedReader;
import java.io.InputStreamReader;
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

    /** 执行 su -c cmd；退出码 0 返回 stdout，否则返回 null */
    private static String exec(String cmd) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
            }
            r.close();
            if (p.waitFor() != 0) {
                return null;
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) { }
            }
        }
    }
}
