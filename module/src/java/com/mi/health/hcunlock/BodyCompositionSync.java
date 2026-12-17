package com.mi.health.hcunlock;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

import android.health.connect.datatypes.Record;

/**
 * v1.3.0 身体成分同步编排层（运行于 HCUnlock 应用进程）。
 *
 * 数据流：
 *   小米运动健康数据库（root 只读）→ {@link MiDbReader} →
 *   逐条转换为 Health Connect 记录（{@link HcBridge}）→ 幂等 upsert 写入 HC。
 *
 * 同步内容（体脂秤 S400 25 项中的核心 8 项）：
 *   体重 / 体脂率 / 肌肉量 / 水分率 / 骨量 / 基础代谢  -> HC 原生类型写入；
 *   BMI / 内脏脂肪 -> HC 无对应原生类型，仅记录日志并在完成信息中提示。
 *
 * 身高特殊规则（需求）：
 *   读取小米侧当前身高，与 HC 中最近一条身高记录比对：
 *     两者一致（|差| ≤ 1cm）→ 不写入；
 *     不一致或 HC 无记录 -> 写入身高达标记录。
 *
 * 同步时机：
 *   - 手动：界面按钮触发 {@link #syncAll(Context, ProgressListener)}（全量历史）；
 *   - 自动：{@link #syncIncremental(Context, ProgressListener)} 轮询小米库中
 *     时间戳晚于上次已同步记录的“体重/身体成分”新行（体脂秤上秤后数据落库即
 *     视为数据变更，以此作为“上秤时机”的 fallback 检测），检出即写入。
 *
 * 幂等性：所有记录使用固定 clientRecordId（"mi_hcunlock_<type>_<epochSec>"），
 * HC 侧按 clientRecordId + version 去重，重复同步不会产生重复记录。
 */
public final class BodyCompositionSync {

    private static final String TAG = "HCUnlockBody";

    /** 进度回调（工作线程触发，调用方需自行切 UI 线程） */
    public interface ProgressListener {
        /** @param done 已处理条数; @param total 计划总数; @param label 当前阶段描述 */
        void onProgress(int done, int total, String label);

        /** 全部结束（ok=false 时 msg 为失败原因） */
        void onDone(boolean ok, String msg);
    }

    /** 身高判定容差（cm）：|小米 - HC| ≤ 1cm 视为一致 */
    static final double HEIGHT_TOLERANCE_CM = 1.0;

    /**
     * HC 批量推送参数（2026-08-23 真机实测）：
     * HC 服务端 API 调用配额极严（availableQuota≈0.675/s → 约 40 次调用/分钟），
     * 超限调用在服务端排队（不立即拒绝），客户端 await 会静默超时。
     * 因此按 100 条记录/次合并调用，1334 条 ≈ 67 次调用，远低于配额。
     */
    static final long RATE_LIMIT_RETRY_MS = 60_000L;
    static final int RATE_LIMIT_MAX_RETRY = 3;
    /** 每次 insertRecords 合并的最大 Record 数 */
    static final int BATCH_RECORDS = 100;
    /** 每批之间的间隔（ms），进一步平滑配额消耗 */
    static final long BATCH_GAP_MS = 1000L;

    static final String PREFS = "body_sync_state";
    static final String KEY_LAST_WEIGHT_TIME = "last_weight_time";
    static final String KEY_LAST_HEIGHT_CM = "last_height_cm";
    static final String KEY_LAST_SYNC_AT = "last_sync_at";
    static final String KEY_AUTO_SYNC = "auto_sync_enabled";

    private static volatile boolean sBusy = false;

    private BodyCompositionSync() {
    }

    // ==================== 对外入口 ====================

    /** 全量历史同步（手动按钮）：读取所有可获取的历史记录并写入 HC */
    public static void syncAll(Context ctx, ProgressListener listener) {
        if (acquire()) {
            try {
                run(ctx, listener, true);
            } finally {
                sBusy = false;
            }
        } else if (listener != null) {
            listener.onDone(false, "已有同步任务进行中，请稍候");
        }
    }

    /** 增量同步（自动轮询 / 界面进入时）：仅同步上次之后的新记录 + 身高比对 */
    public static void syncIncremental(Context ctx, ProgressListener listener) {
        if (acquire()) {
            try {
                run(ctx, listener, false);
            } finally {
                sBusy = false;
            }
        } else if (listener != null) {
            listener.onDone(false, "已有同步任务进行中，请稍候");
        }
    }

    public static boolean isBusy() {
        return sBusy;
    }

    private static synchronized boolean acquire() {
        if (sBusy) {
            return false;
        }
        sBusy = true;
        return true;
    }

    // ==================== 主流程 ====================

    private static void run(Context ctx, ProgressListener listener, boolean full) {
        if (!HcBridge.isSupported(ctx)) {
            done(listener, false, "需要 Android 14+（Health Connect framework API）");
            return;
        }
        // 权限自检；不足时尝试 root 自动授权，仍不足则引导手动授权
        if (!HcBridge.hasAllPerms(ctx)) {
            boolean rooted = Autogrant.tryGrant(ctx, HcBridge.REQUIRED_PERMS);
            if (!HcBridge.hasAllPerms(ctx)) {
                if (rooted) {
                    done(listener, false, "已尝试 root 授权但仍未生效，请在 HCUnlock 入口手动授权："
                            + "打开 Health Connect 权限页");
                } else {
                    done(listener, false, "Health Connect 权限不足，请授予 HCUnlock 健康数据权限"
                            + "（可在“打开 Health Connect”后进入权限管理，或在 KernelSU 给 HCUnlock root 后重试）");
                }
                return;
            }
            if (listener != null) {
                listener.onProgress(0, 0, "已自动补授 Health Connect 权限");
            }
        }

        StringBuilder err = new StringBuilder();
        String src = MiDbReader.locateDb(err);
        if (src == null) {
            done(listener, false, err.length() > 0 ? err.toString()
                    : "无法定位小米运动健康数据库：请先登录并打开小米运动健康");
            return;
        }
        android.database.sqlite.SQLiteDatabase db = MiDbReader.openDb(ctx, src, err);
        if (db == null) {
            done(listener, false, err.length() > 0 ? err.toString()
                    : "打开数据库副本失败（root 通道不可用？）");
            return;
        }
        // 身高库（fitness_user），失败不致命
        android.database.sqlite.SQLiteDatabase userDb = null;
        try {
            String userSrc = MiDbReader.locateUserDb(err);
            if (userSrc != null) {
                userDb = MiDbReader.openDb(ctx, userSrc, err);
            }
        } catch (Throwable ignored) {
            userDb = null;
        }
        try {
            runWithDb(ctx, listener, full, db, userDb, err);
        } finally {
            try {
                db.close();
            } catch (Throwable ignored) {
            }
            if (userDb != null) {
                try {
                    userDb.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void runWithDb(Context ctx, ProgressListener listener, boolean full,
                                  android.database.sqlite.SQLiteDatabase db,
                                  android.database.sqlite.SQLiteDatabase userDb,
                                  StringBuilder err) {
        List<MiDbReader.BmiItem> all = MiDbReader.readWeights(db, err);
        if (all == null || all.isEmpty()) {
            if (all == null) {
                done(listener, false, err.length() > 0 ? err.toString() : "读取体重记录失败");
                return;
            }
            done(listener, false, "数据库中没有体脂秤测量记录");
            return;
        }

        // 全量 vs 增量过滤
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long cursor = 0;
        if (!full) {
            cursor = sp.getLong(KEY_LAST_WEIGHT_TIME, 0L);
        }
        List<MiDbReader.BmiItem> todo = new ArrayList<MiDbReader.BmiItem>();
        StringBuilder skipped = new StringBuilder();
        for (MiDbReader.BmiItem it : all) {
            if (!full && it.time <= cursor) {
                continue;
            }
            if (it.isEmpty()) {
                continue;
            }
            todo.add(it);
        }
        if (todo.isEmpty()) {
            // 无新记录：仍执行身高比对（身高变更可能独立于体重）
            long t0 = System.currentTimeMillis();
            syncHeight(ctx, sp, db, userDb, listener, t0 / 1000L);
            done(listener, true, "暂无新的身体数据（身高检查完成）");
            return;
        }

        long lastWeightTime = cursor;
        int total = todo.size();
        List<Record> pending = new ArrayList<Record>();
        for (int i = 0; i < total; i++) {
            MiDbReader.BmiItem item = todo.get(i);
            if (listener != null) {
                listener.onProgress(i, total, "解析身体数据 " + item.time);
            }
            collectItemRecords(item, pending, skipped);
            if (item.time > lastWeightTime) {
                lastWeightTime = item.time;
            }
            if (pending.size() >= BATCH_RECORDS) {
                String batchErr = flushRecords(ctx, pending, i + 1, total, listener);
                if (batchErr != null) {
                    done(listener, false, "同步中断于第 " + (i + 1) + " 条: " + batchErr);
                    return;
                }
                pending.clear();
                // 断点续传：每批落盘，中断后下次从该点继续
                sp.edit().putLong(KEY_LAST_WEIGHT_TIME, lastWeightTime).apply();
                sleepMs(BATCH_GAP_MS);
            }
        }
        // 尾部不足一批的记录
        if (!pending.isEmpty()) {
            String batchErr = flushRecords(ctx, pending, total, total, listener);
            if (batchErr != null) {
                done(listener, false, "同步中断于末批: " + batchErr);
                return;
            }
        }

        // 身高比对（最后一次请求携带; 每次全量/增量结束都校验）
        StringBuilder heightNote = new StringBuilder();
        boolean heightOk = syncHeight(ctx, sp, db, userDb, listener, lastWeightTime, heightNote);
        if (!heightOk) {
            Log.w(TAG, "height sync note: " + heightNote);
        }

        SharedPreferences.Editor ed = sp.edit()
                .putLong(KEY_LAST_WEIGHT_TIME, lastWeightTime)
                .putLong(KEY_LAST_SYNC_AT, System.currentTimeMillis());
        ed.apply();

        StringBuilder msg = new StringBuilder();
        msg.append("完成：本次处理 ").append(total).append(" 条上秤记录");
        if (skipped.length() > 0) {
            msg.append("；跳过（HC 无原生类型）: ").append(skipped);
        }
        if (heightNote.length() > 0) {
            msg.append("；").append(heightNote);
        }
        done(listener, true, msg.toString());
    }

    private static boolean isFinite(Double v) {
        return v != null && !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private static boolean isFinitePositive(Double v) {
        return isFinite(v) && v > 0.0;
    }

    private static boolean isFiniteInOpenRange(Double v, double minExclusive, double maxExclusive) {
        return isFinite(v) && v > minExclusive && v < maxExclusive;
    }

    /**
     * 计算符合 Health Connect 定义的瘦体重（去脂体重，kg = 体重 × (1 - 体脂率/100)）。
     * 小米运动健康不同体脂秤（如 S800）的 muscleMass 字段可能存的是肌肉率百分比而非 kg，
     * 且肌肉量不含骨量；因此优先用体重与体脂率计算。
     * 若缺少有效体脂率，再回退到 muscleKg（若 >= weightKg 且 < 100 视为百分比并换算）。
     * 最终结果必须满足 > 0 且 < weightKg，否则返回 null（不写入）。
     */
    static Double resolveLeanBodyMassKg(MiDbReader.BmiItem item) {
        if (item == null || !isFinitePositive(item.weightKg) || item.weightKg > 1000.0) {
            return null;
        }
        double weight = item.weightKg;
        if (isFiniteInOpenRange(item.bodyFatRate, 0.0, 100.0)) {
            double lbm = weight * (1.0 - item.bodyFatRate / 100.0);
            return (lbm > 0.0 && lbm < weight) ? lbm : null;
        }
        if (isFinitePositive(item.muscleKg)) {
            double candidate = item.muscleKg;
            if (candidate >= weight && candidate < 100.0) {
                candidate = weight * candidate / 100.0;
            }
            return (candidate > 0.0 && candidate < weight) ? candidate : null;
        }
        return null;
    }

    /**
     * 把单条体脂秤记录转换为 HC Records 并加入待写批次。
     * BMI / 内脏脂肪：HC 无原生类型，仅记录 skip 提示。
     */
    private static void collectItemRecords(MiDbReader.BmiItem item,
                                           List<Record> pending, StringBuilder skipped) {
        long t = item.time;
        boolean validWeight = isFinitePositive(item.weightKg) && item.weightKg <= 1000.0;
        if (validWeight) {
            pending.add(HcBridge.makeWeight(t, item.weightKg));
        }
        if (isFiniteInOpenRange(item.bodyFatRate, 0.0, 100.0)) {
            pending.add(HcBridge.makeBodyFat(t, item.bodyFatRate));
        }
        Double leanKg = resolveLeanBodyMassKg(item);
        if (leanKg != null) {
            pending.add(HcBridge.makeLeanBodyMass(t, leanKg));
        }
        if (validWeight && isFiniteInOpenRange(item.waterPct, 0.0, 100.0)) {
            pending.add(HcBridge.makeBodyWaterMass(t, item.weightKg, item.waterPct));
        }
        if (isFinitePositive(item.boneKg) && item.boneKg <= 1000.0
                && (!validWeight || item.boneKg < item.weightKg)) {
            pending.add(HcBridge.makeBoneMass(t, item.boneKg));
        }
        if (isFinitePositive(item.bmrKcal) && item.bmrKcal <= 10000.0) {
            pending.add(HcBridge.makeBasalMetabolicRate(t, item.bmrKcal));
        }
        if (item.bmi != null && skipped.indexOf("BMI") < 0) {
            skipped.append(skipped.length() > 0 ? "、BMI" : "BMI");
        }
        if (item.visceralFat != null && skipped.indexOf("内脏脂肪") < 0) {
            skipped.append(skipped.length() > 0 ? "、内脏脂肪" : "内脏脂肪");
        }
    }

    /**
     * 批量写入 HC；RATE_LIMIT（服务端配额排队）时等待后重试。
     * @return null=成功，否则错误信息
     */
    private static String flushRecords(Context ctx, List<Record> batch,
                                       int doneCount, int total,
                                       ProgressListener listener) {
        String err = HcBridge.insertRecords(ctx, batch);
        if (err != null && err.contains("RATE_LIMIT")) {
            for (int r = 1; r <= RATE_LIMIT_MAX_RETRY && err != null; r++) {
                if (listener != null) {
                    listener.onProgress(doneCount, total,
                            "触发 HC 速率限制，等待 " + (RATE_LIMIT_RETRY_MS / 1000L)
                                    + "s 后重试（第 " + r + "/" + RATE_LIMIT_MAX_RETRY + " 次）");
                }
                sleepMs(RATE_LIMIT_RETRY_MS);
                err = HcBridge.insertRecords(ctx, batch);
            }
        }
        return err;
    }

    /**
     * 身高同步：小米侧身高 vs HC 最近身高，一致（<=1cm）才不写入。
     *
     * 2026-08-23 真机修复：HC 服务端负载（写入排队）时 readLatest 会超时/失败，
     * 若据此误判"HC 无记录"会在每次轮询重复写入身高（已污染 HC）。
     * 修复：读取失败时回退到本地缓存的上次确认身高（KEY_LAST_HEIGHT_CM），
     * 缓存同样无法确认时（首次）才写入。
     *
     * @return 是否成功完成（无异常）；false 时 note 说明原因
     */
    private static boolean syncHeight(Context ctx, SharedPreferences sp,
                                      android.database.sqlite.SQLiteDatabase db,
                                      android.database.sqlite.SQLiteDatabase userDb,
                                      ProgressListener listener, long refTime,
                                      StringBuilder note) {
        StringBuilder err = new StringBuilder();
        double miCm = MiDbReader.readHeightCm(userDb, db, err);
        if (miCm <= 0) {
            if (note != null) {
                note.append("未找到小米侧身高数据，跳过身高同步");
            }
            return true;
        }
        // 1. 读 HC 最近身高（失败不致命）
        StringBuilder readErr = new StringBuilder();
        Record latest = HcBridge.readLatest(ctx, android.health.connect.datatypes.HeightRecord.class,
                0L, readErr);
        double hcCm = latest != null ? HcBridge.heightCmOf(latest) : -1;
        boolean hcKnown = hcCm > 0;
        if (!hcKnown && readErr.length() > 0) {
            Log.w(TAG, "readLatest failed, fallback to cache: " + readErr);
            // 2. 回退：本地缓存的上次确认身高（避免 HC 负载时误判为无记录）
            float cached = sp.getFloat(KEY_LAST_HEIGHT_CM, 0f);
            if (cached > 0) {
                hcCm = cached;
                hcKnown = true;
            }
        }
        if (!hcKnown) {
            // 3. 首次无任何参照：写入
            Log.i(TAG, "no height reference in HC, write " + ((int) miCm) + "cm");
        } else if (Math.abs(miCm - hcCm) <= HEIGHT_TOLERANCE_CM) {
            // 一致：不写入
            if (listener != null) {
                listener.onProgress(0, 0, "身高一致（" + ((int) miCm) + "cm），不写入");
            }
            if (note != null) {
                note.append("身高一致（").append((int) miCm).append("cm），未写入");
            }
            return true;
        } else {
            Log.i(TAG, "height differs: mi=" + miCm + " hc=" + hcCm + ", write");
        }
        long t = refTime > 0 ? refTime : System.currentTimeMillis() / 1000L;
        String werr = HcBridge.insertRecords(ctx,
                java.util.Collections.<Record>singletonList(HcBridge.makeHeight(t, miCm)));
        if (werr != null) {
            if (note != null) {
                note.append("身高写入失败: ").append(werr);
            }
            return false;
        }
        sp.edit().putFloat(KEY_LAST_HEIGHT_CM, (float) miCm).apply();
        if (listener != null) {
            listener.onProgress(0, 0, "身高不一致，已写入 HC（" + ((int) miCm) + "cm）");
        }
        if (note != null) {
            note.append("身高 ").append((int) miCm)
                    .append("cm 与 HC 不一致（HC=")
                    .append(hcCm > 0 ? String.format(java.util.Locale.US, "%.1f", hcCm) : "无记录")
                    .append("cm），已写入");
        }
        return true;
    }

    /** 无 refTime 的轻量身高检查（增量无新体重记录时调用） */
    private static boolean syncHeight(Context ctx, SharedPreferences sp,
                                      android.database.sqlite.SQLiteDatabase db,
                                      android.database.sqlite.SQLiteDatabase userDb,
                                      ProgressListener listener, long refTime) {
        return syncHeight(ctx, sp, db, userDb, listener, refTime, null);
    }

    private static void done(ProgressListener listener, boolean ok, String msg) {
        Log.i(TAG, (ok ? "OK: " : "FAIL: ") + msg);
        if (listener != null) {
            listener.onDone(ok, msg);
        }
    }

    private static void sleepMs(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ==================== Root 自动授权 ====================

    /** 通过 root pm grant 为本应用补授 HC 权限（每次同步前兜底） */
    static final class Autogrant {
        private Autogrant() {
        }

        /** @return pm grant 是否至少执行成功一次（不代表最终全部生效） */
        static boolean tryGrant(Context ctx, String[] perms) {
            boolean anyOk = false;
            for (String p : perms) {
                String out = SuStatus.execRoot("pm grant " + ctx.getPackageName() + " " + p
                        + " 2>&1");
                if (out != null && !out.toLowerCase().contains("denied")
                        && !out.toLowerCase().contains("exception")
                        && !out.toLowerCase().contains("not a changeable")) {
                    anyOk = true;
                }
            }
            Log.i(TAG, "autogrant attempted, anyOk=" + anyOk);
            return anyOk;
        }
    }
}
