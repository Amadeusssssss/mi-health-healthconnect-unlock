package com.mi.health.hcunlock;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.Arrays;
import java.util.List;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * v1.2.0 手动同步历史数据（守护线程版）。
 *
 * 原理（基于 com.mi.health v3.58.0 逆向）：
 *   HealthConnectComponent.checkAndStartSync() 是无状态公开方法，内部通过
 *   ScopeExtKt.scope(Dispatchers.IO) 启动协程，非大陆区域且已安装 HC 时依次：
 *     HealthConnectDBTriggerUtils.updateTriggersIfNeeded()
 *     HealthConnectSyncUtils.syncDailyRecords(["step","hr","spo2","calorie","sleep"])
 *     HealthConnectSyncUtils.syncReport()
 *   各类型 BaseSyncBiz.syncBiz() 查询最近 7 天（RECORD_MAX_LIFETIME=604800s）
 *   未同步记录并回填 Health Connect —— 即"历史数据补同步"。
 *
 * 触发通道（MIUI/HyperOS 包可见性限制下唯一可靠通道）：
 *   配套界面持有 root，向 {@code <filesDir>/hcunlock/sync.req} 写入请求；
 *   本类在 :device 进程内（与应用同 uid，无包可见性问题）轮询该文件，
 *   发现请求后反射调用 checkAndStartSync()，把结果写回 sync.resp 并删除请求。
 *   请求/结果文件由应用进程先创建，保证属主与 SELinux 标签正确。
 */
public final class ManualSync {

    private static final String TAG = "[HCUnlock][ManualSync]";

    private static final String HC_COMPONENT_CLS =
            "com.xiaomi.fitness.repo.healthconnect.HealthConnectComponent";
    private static final String SYNC_UTILS_CLS =
            "com.xiaomi.fitness.repo.healthconnect.utils.HealthConnectSyncUtils";

    /** checkAndStartSync 内 syncDailyRecords 传入的类型列表 */
    private static final String[] SYNC_TYPES = {"step", "hr", "spo2", "calorie", "sleep"};

    /** 同步队列模板行取值（从已同步行确认） */
    private static final String UID = "1223176628";
    private static final int TZ_OFFSET = 28800;

    private static final long POLL_MS = 2000L;
    private static final long BATCH_DAYS = 7L;
    private static final long BATCH_WAIT_MS = 15000L;
    private static final int BATCH_MAX_STALL = 8;   // 15s * 8 = 2min 无进展视为未完成
    private static final int BATCH_MAX_RETRY = 3;   // 未完成时重试同一批的次数上限

    /** 全量批窗口（供 DAO 钩子读取；未激活时正常同步不受影响） */
    private static volatile boolean sBatchActive = false;
    private static volatile long sBatchStart = 0L;
    private static volatile long sBatchEnd = 0L;

    private static volatile boolean sStarted = false;

    private ManualSync() {
    }

    /** DAO 钩子查询是否处于全量批窗口 */
    public static boolean isBatchActive() {
        return sBatchActive;
    }

    public static long getBatchStart() {
        return sBatchStart;
    }

    public static long getBatchEnd() {
        return sBatchEnd;
    }

    /** 在 :device 进程内启动监听线程（幂等；仅应在 :device 进程调用） */
    public static void start(Context ctx, ClassLoader cl) {
        if (sStarted) {
            return;
        }
        sStarted = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    loop(ctx, cl);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + " watcher died: " + t);
                }
            }
        }, "HCUnlock-ManualSync");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
        XposedBridge.log(TAG + " watcher started (pid=" + android.os.Process.myPid() + ")");
    }

    private static void loop(Context ctx, ClassLoader cl) {
        File dir = new File(ctx.getFilesDir(), "hcunlock");
        dir.mkdirs();
        File req = new File(dir, "sync.req");
        File resp = new File(dir, "sync.resp");
        // 请求文件由应用进程创建（应用属主 + 正确 SELinux 标签，
        // 之后 root 只需向已有文件写入内容）
        if (!req.exists()) {
            try {
                req.createNewFile();
            } catch (Throwable ignored) {
                // 目录不可写则放弃，UI 侧会给出提示
            }
        }
        resp.delete(); // 清理上一轮结果，避免误读

        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                return;
            }
            boolean pending = req.exists() && req.length() > 0;
            if (!pending) {
                continue;
            }
            String body = read(req).trim();
            String result;
            if (body.startsWith("full")) {
                // 立即回执 started,UI/Waiting 侧能快速感知,不再死等数小时
                write(resp, "started " + System.currentTimeMillis());
                result = runFullSync(ctx, cl, body, resp);
            } else {
                result = trigger(cl) ? "ok" : "err";
            }
            XposedBridge.log(TAG + " manual sync result: " + result);
            write(resp, result + " " + System.currentTimeMillis());
            req.delete();
        }
    }

    // ==================== 全量历史同步 ====================

    /**
     * 全量：镜像入队 + 分批同步。body 支持 full 或 full:startSec:endSec（指定范围，便于局部验证）。
     */
    private static String runFullSync(Context ctx, ClassLoader cl, String body, File resp) {
        long[] range = parseRange(body);
        HcUnlock.ensureSyncDaosReady(cl);
        Object db = null;
        try {
            db = openSourceDb(cl);
            if (db == null) {
                return "err no-db";
            }
            long before = countAll(db);
            mirrorPending(db, range);
            long after = countAll(db);
            XposedBridge.log(TAG + " mirror done: +" + (after - before) + " rows");
            int batches = batchSync(db, cl, range, resp);
            return "fullok mirrored=" + (after - before) + " batches=" + batches;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " full sync failed: " + t);
            return "err " + t;
        }
        // 注意：db 是 Room 共享连接，不 close
    }

    /** 解析 full[:start:end]；无范围返回 null */
    private static long[] parseRange(String body) {
        if (body == null) {
            return null;
        }
        String[] parts = body.split(":");
        if (parts.length >= 3) {
            try {
                return new long[]{Long.parseLong(parts[1].trim()), Long.parseLong(parts[2].trim())};
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    /**
     * 复用 Room 自身连接（SupportSQLiteDatabase）：避免 openDatabase 与 Room
     * 连接池冲突（SQLiteDatabase 受限模式）。通过 BaseSyncBiz.getDbInstance()
     * 触发 lazy 初始化拿到 FitnessDatabase，再取 OpenHelper 的可写数据库。
     */
    private static Object openSourceDb(ClassLoader cl) {
        try {
            Class<?> utils = XposedHelpers.findClass(SYNC_UTILS_CLS, cl);
            Object inst = XposedHelpers.getStaticObjectField(utils, "INSTANCE");
            Object biz = XposedHelpers.callMethod(inst, "getHrBiz");
            java.lang.reflect.Method m = findMethodRecursive(biz.getClass(), "getDbInstance");
            if (m == null) {
                throw new NoSuchMethodException("getDbInstance not found in " + biz.getClass()
                        + " hierarchy");
            }
            m.setAccessible(true);
            Object db = m.invoke(biz);
            Object helper = XposedHelpers.callMethod(db, "getOpenHelper");
            Object writable = XposedHelpers.callMethod(helper, "getWritableDatabase");
            XposedBridge.log(TAG + " room db ok: " + writable.getClass().getName());
            return writable;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " open db failed: " + t);
            return null;
        }
    }

    /** 沿继承链查找声明方法（private 也可） */
    private static java.lang.reflect.Method findMethodRecursive(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name);
            } catch (NoSuchMethodException ignored) {
                // 继续沿父类查找
            }
        }
        return null;
    }

    /** 对 SupportSQLiteDatabase 反射执行 SQL（接口方法，public 可反射） */
    private static void execSql(Object db, String sql) {
        XposedHelpers.callMethod(db, "execSQL", sql);
    }

    /** 反射 query 返回 Cursor（SupportSQLiteDatabase.query(String, Object[])） */
    private static android.database.Cursor rawQuery(Object db, String sql, Object[] args) {
        if (args == null) {
            args = new Object[0];
        }
        return (android.database.Cursor) XposedHelpers.callMethod(
                db, "query", (Object) sql, (Object) args);
    }

    /**
     * 镜像入队：把源表中缺失的未同步行补进同步队列（status=0）。
     * 主键 (uid,dataType,type,sid,key,time) 天然去重（INSERT OR IGNORE）。
     * range 非空时仅镜像该时间范围（调试用）。
     */
    private static void mirrorPending(Object db, long[] range) {
        String rangeSql = range == null ? "" : " AND r.time >= " + range[0] + " AND r.time < " + range[1];
        String[] sqls = {
                // hr：修复 date_time -> time（手环 08:00 快照坏记录防护）
                "INSERT OR IGNORE INTO health_connect_sync_info\n" +
                        "(uid,dataType,type,sid,key,time,timeZoneOffset,value,editedValue,status,isDeleted,recordId,clientRecordId,startTime,endTime)\n" +
                        "SELECT '" + UID + "',0,'hr',r.sid,r.key,r.time," + TZ_OFFSET + "," +
                        "REPLACE(IFNULL(r.value,''),'date_time','time'),NULL,0,0,NULL,NULL," +
                        "(r.time/600)*600,(r.time/600)*600+1799\n" +
                        "FROM hr_record r WHERE r.isDeleted=0 AND r.key='heart_rate'\n" +
                        "AND r.value LIKE '%time%'" + rangeSql,
                // step
                "INSERT OR IGNORE INTO health_connect_sync_info\n" +
                        "(uid,dataType,type,sid,key,time,timeZoneOffset,value,editedValue,status,isDeleted,recordId,clientRecordId,startTime,endTime)\n" +
                        "SELECT '" + UID + "',0,'step',r.sid,r.key,r.time," + TZ_OFFSET + "," +
                        "IFNULL(r.value,''),NULL,0,0,NULL,NULL," +
                        "(r.time/600)*600,(r.time/600)*600+1799\n" +
                        "FROM step_record r WHERE r.isDeleted=0 AND r.key='steps'\n" +
                        "AND r.value IS NOT NULL AND r.value <> ''" + rangeSql,
                // spo2
                "INSERT OR IGNORE INTO health_connect_sync_info\n" +
                        "(uid,dataType,type,sid,key,time,timeZoneOffset,value,editedValue,status,isDeleted,recordId,clientRecordId,startTime,endTime)\n" +
                        "SELECT '" + UID + "',0,'spo2',r.sid,r.key,r.time," + TZ_OFFSET + "," +
                        "IFNULL(r.value,''),NULL,0,0,NULL,NULL," +
                        "(r.time/600)*600,(r.time/600)*600+1799\n" +
                        "FROM spo2_record r WHERE r.isDeleted=0 AND r.key='spo2'\n" +
                        "AND r.value IS NOT NULL AND r.value <> ''" + rangeSql,
                // calorie
                "INSERT OR IGNORE INTO health_connect_sync_info\n" +
                        "(uid,dataType,type,sid,key,time,timeZoneOffset,value,editedValue,status,isDeleted,recordId,clientRecordId,startTime,endTime)\n" +
                        "SELECT '" + UID + "',0,'calorie',r.sid,r.key,r.time," + TZ_OFFSET + "," +
                        "IFNULL(r.value,''),NULL,0,0,NULL,NULL," +
                        "(r.time/600)*600,(r.time/600)*600+1799\n" +
                        "FROM calorie_record r WHERE r.isDeleted=0 AND r.key='calories'\n" +
                        "AND r.value IS NOT NULL AND r.value <> ''" + rangeSql,
                // sleep
                "INSERT OR IGNORE INTO health_connect_sync_info\n" +
                        "(uid,dataType,type,sid,key,time,timeZoneOffset,value,editedValue,status,isDeleted,recordId,clientRecordId,startTime,endTime)\n" +
                        "SELECT '" + UID + "',0,'sleep',r.sid,r.key,r.time," + TZ_OFFSET + "," +
                        "IFNULL(r.value,''),NULL,0,0,NULL,NULL," +
                        "(r.time/600)*600,(r.time/600)*600+1799\n" +
                        "FROM sleep_segment r WHERE r.isDeleted=0 AND r.key='sleep'\n" +
                        "AND r.value IS NOT NULL AND r.value <> ''" + rangeSql
        };
        for (String sql : sqls) {
            try {
                XposedHelpers.callMethod(db, "beginTransaction");
                try {
                    execSql(db, sql);
                    XposedHelpers.callMethod(db, "setTransactionSuccessful");
                } finally {
                    XposedHelpers.callMethod(db, "endTransaction");
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + " mirror sql failed: " + t);
            }
        }
    }

    private static long countAll(Object db) {
        try (android.database.Cursor c = rawQuery(db,
                "SELECT COUNT(*) FROM health_connect_sync_info", null)) {
            return c.moveToFirst() ? c.getLong(0) : 0;
        }
    }

    /** 分批触发同步：按 7 天窗口推进，轮询批内未同步数归零后再前进。返回批次总数。 */
    private static int batchSync(Object db, ClassLoader cl, long[] range, File resp) {
        int batchCount = 0;
        for (String type : SYNC_TYPES) {
            long[] mm = minMaxPending(db, type);
            if (mm == null) {
                continue;
            }
            long cursor = mm[0];
            long last = mm[1] + 1;
            if (range != null) {
                cursor = Math.max(cursor, range[0]);
                last = Math.min(last, range[1]);
            }
            if (cursor >= last) {
                continue;
            }
            XposedBridge.log(TAG + " batch sync type=" + type + " from=" + cursor);
            int sameBatchRetry = 0;
            while (cursor < last) {
                long bEnd = cursor + BATCH_DAYS * 86400L;
                if (bEnd > last) {
                    bEnd = last;
                }
                sBatchStart = cursor;
                sBatchEnd = bEnd;
                sBatchActive = true;
                // 按批回写进度,界面“同步进度”行可实时展示
                write(resp, "progress " + type + " " + cursor);
                try {
                    if (!trigger(cl)) {
                        XposedBridge.log(TAG + " trigger failed at " + cursor);
                    }
                    // 轮询直到批内清零;未清零时重试同一批(避免推进导致漏同步)
                    long remain = 1;
                    int stall = 0;
                    while (stall < BATCH_MAX_STALL) {
                        try {
                            Thread.sleep(BATCH_WAIT_MS);
                        } catch (InterruptedException e) {
                            return batchCount;
                        }
                        remain = countPending(db, type, cursor, bEnd);
                        if (remain == 0) {
                            break;
                        }
                        stall++;
                    }
                    if (remain == 0) {
                        XposedBridge.log(TAG + " batch done type=" + type + " to=" + bEnd);
                        cursor = bEnd;
                        batchCount++;
                        sameBatchRetry = 0;
                    } else {
                        sameBatchRetry++;
                        XposedBridge.log(TAG + " batch remain=" + remain
                                + " retry=" + sameBatchRetry
                                + " type=" + type + " at=" + cursor);
                        if (sameBatchRetry >= BATCH_MAX_RETRY) {
                            XposedBridge.log(TAG
                                    + " batch stuck after retries, skip type="
                                    + type + " to=" + bEnd);
                            cursor = bEnd;
                            batchCount++;
                            sameBatchRetry = 0;
                        }
                        // 否则 continue:下一轮循环重新触发同一批
                    }
                } finally {
                    sBatchActive = false;
                }
            }
        }
        return batchCount;
    }

    /** 某类型未同步记录的时间范围；无则返回 null */
    private static long[] minMaxPending(Object db, String type) {
        try (android.database.Cursor c = rawQuery(db,
                "SELECT MIN(time), MAX(time) FROM health_connect_sync_info "
                        + "WHERE type=? AND status=0", new Object[]{type})) {
            if (c.moveToFirst() && !c.isNull(0)) {
                return new long[]{c.getLong(0), c.getLong(1)};
            }
        }
        return null;
    }

    /** 批窗口内某类型的未同步剩余数 */
    private static long countPending(Object db, String type, long start, long end) {
        try (android.database.Cursor c = rawQuery(db,
                "SELECT COUNT(*) FROM health_connect_sync_info "
                        + "WHERE type=? AND status=0 AND time>=? AND time<?",
                new Object[]{type, start, end})) {
            return c.moveToFirst() ? c.getLong(0) : 0;
        }
    }

    /**
     * 触发一次完整的历史同步。优先调用官方入口 checkAndStartSync()（包含
     * updateTriggersIfNeeded + syncDailyRecords + syncReport），失败时兜底直接
     * 调用 HealthConnectSyncUtils.syncDailyRecords(types)。
     */
    private static boolean trigger(ClassLoader cl) {
        try {
            Class<?> component = XposedHelpers.findClass(HC_COMPONENT_CLS, cl);
            Object inst = XposedHelpers.newInstance(component);
            XposedHelpers.callMethod(inst, "checkAndStartSync");
            XposedBridge.log(TAG + " checkAndStartSync() invoked");
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " checkAndStartSync() failed: " + t);
        }
        try {
            Class<?> utils = XposedHelpers.findClass(SYNC_UTILS_CLS, cl);
            Object inst = XposedHelpers.getStaticObjectField(utils, "INSTANCE");
            List<String> types = Arrays.asList(SYNC_TYPES);
            XposedHelpers.callMethod(inst, "syncDailyRecords", types);
            XposedBridge.log(TAG + " syncDailyRecords() invoked (fallback)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " syncDailyRecords() failed: " + t);
            return false;
        }
    }

    private static String read(File f) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line);
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static void write(File f, String content) {
        try (FileWriter w = new FileWriter(f, false)) {
            w.write(content);
            w.flush();
        } catch (Throwable ignored) {
        }
    }
}
