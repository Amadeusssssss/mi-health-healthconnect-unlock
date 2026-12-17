package com.mi.health.hcunlock;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 读取小米运动健康本地数据库（只读），为 v1.3.0 身体成分同步提供数据源。
 *
 * 数据源（与模块说明/逆向一致）：
 *   /data/data/com.mi.health/databases/<账号UID>/cn/fitness_data   (SQLite, WAL)
 *     体重/身体成分表: weight_item_record  (time 秒, value JSON, key='weight', isDeleted=0)
 *        value 为体脂秤整条 JSON：weight / bmi / body_fat_rate / visceral_fat … 共 25 项
 *     身高: 位于用户资料表（不同版本表名/列名不同），采用自适应发现
 *
 * 读取通道（不依赖 Termux/sqlite3 二进制，v1.3.1 真机适配）：
 *   1. root(su) 把 fitness_data + -wal + -shm 三件套复制到 HCUnlock 应用私有目录；
 *   2. 应用进程用系统内置 SQLiteDatabase（OPEN_READONLY）直接查询副本。
 *
 * 由于各版本表结构与 value 键名略有差异，本类采用“候选 SQL 变体 + JSON 键名宽匹配”
 * 的自适应策略：主方案失败自动回退，并把实际遇到的表名/键名写入日志便于排障。
 */
public final class MiDbReader {

    private static final String TAG = "HCUnlockBody";

    /** 单次读出的最大历史记录数（避免全量 OOM；超出时按时间倒序取最近 N 条） */
    private static final int MAX_ROWS = 2000;

    private static String sSrcDbPath;
    private static String sSrcUserDbPath;

    private MiDbReader() {
    }

    // ==================== 定位 + 导出（root 通道） ====================

    /** 定位小米运动健康主数据库；失败返回 null（错误写入 errOut） */
    public static String locateDb(StringBuilder errOut) {
        if (sSrcDbPath != null) {
            return sSrcDbPath;
        }
        // 多账号 UID 目录时取最近修改的 fitness_data
        String out = SuStatus.execRoot(
                "ls -t /data/data/com.mi.health/databases/*/cn/fitness_data 2>/dev/null | head -1");
        if (out != null) {
            String path = out.trim();
            if (!path.isEmpty()) {
                sSrcDbPath = path;
                return path;
            }
        }
        // 兜底：直接列目录
        String alt = SuStatus.execRoot(
                "ls /data/data/com.mi.health/databases/*/cn/ 2>/dev/null | grep fitness_data | head -1");
        Log.w(TAG, "locateDb fallback: " + alt);
        if (errOut != null && errOut.length() == 0) {
            errOut.append("未找到 fitness_data 数据库：请确认已登录小米账号并打开过小米运动健康");
        }
        return null;
    }

    /** 定位用户资料库 fitness_user（身高所在库）；失败返回 null */
    public static String locateUserDb(StringBuilder errOut) {
        if (sSrcUserDbPath != null) {
            return sSrcUserDbPath;
        }
        String out = SuStatus.execRoot(
                "ls /data/data/com.mi.health/databases/fitness_user 2>/dev/null | head -1");
        if (out != null) {
            String path = out.trim();
            if (!path.isEmpty()) {
                sSrcUserDbPath = path;
                Log.i(TAG, "user db: " + path);
                return path;
            }
        }
        return null;
    }

    /**
     * root 复制数据库三件套到应用私有目录并以只读方式打开。
     * @return 打开的 SQLiteDatabase（调用方负责 close）；失败返回 null
     */
    public static SQLiteDatabase openDb(Context ctx, String srcDbPath, StringBuilder errOut) {
        return openDbInternal(ctx, srcDbPath, errOut);
    }

    private static SQLiteDatabase openDbInternal(Context ctx, String srcDbPath,
                                                 StringBuilder errOut) {
        File dir = new File(new File(ctx.getFilesDir(), "hcunlock"), "db");
        dir.mkdirs();
        if (!dir.exists()) {
            if (errOut != null) {
                errOut.append("应用私有目录不可用");
            }
            return null;
        }
        // root: 复制两件套（数据 + wal，不复制 shm！shm 是 WAL 索引，复制过时的
        // shm 会让 SQLite 信任过期 wal-index 定位错误页 -> SIGBUS（实测崩溃））
        String appDir = dir.getAbsolutePath();
        // 目标文件名取源文件 basename（fitness_data / fitness_user 通用）
        String baseName = srcDbPath.substring(srcDbPath.lastIndexOf('/') + 1);
        // 注意路径拼接用绝对路径，避免通配符之外的 shell 注入
        String cmd = "mkdir -p " + appDir
                + " && rm -f '" + appDir + "/" + baseName + "' '" + appDir + "/" + baseName + "-wal' '" + appDir + "/" + baseName + "-shm' 2>/dev/null"
                + "; cp -f '" + srcDbPath + "'-wal '" + srcDbPath + "' " + appDir + "/ 2>/dev/null"
                + "; U=$(stat -c %u /data/data/com.mi.health.hcunlock 2>/dev/null)"
                + "; G=$(stat -c %g /data/data/com.mi.health.hcunlock 2>/dev/null)"
                + "; [ -n \"$U\" ] && chown -R $U:$G " + appDir + " 2>/dev/null"
                + "; echo \"$(stat -c %s '" + srcDbPath + "' 2>/dev/null) $(stat -c %s '" + appDir + "/" + baseName + "' 2>/dev/null)\"";
        String out = SuStatus.execRoot(cmd);
        if (out == null) {
            if (errOut != null) {
                errOut.append("root 复制数据库失败（KernelSU 未授权？）");
            }
            return null;
        }
        File local = new File(dir, baseName);
        if (!local.exists() || local.length() == 0) {
            if (errOut != null) {
                errOut.append("数据库副本未生成: " + appDir + "/" + baseName);
            }
            Log.w(TAG, "cp result: " + out);
            return null;
        }
        // 大小校验：副本必须与源一致（截断/不完整直接判失败，避免 SQLite 读坏页崩溃）
        try {
            String[] parts = out.trim().split(" +");
            if (parts.length >= 2) {
                long srcSize = Long.parseLong(parts[0]);
                long dstSize = Long.parseLong(parts[1]);
                if (srcSize > 0 && srcSize != dstSize) {
                    if (errOut != null) {
                        errOut.append("数据库副本不完整: src=" + srcSize + " dst=" + dstSize);
                    }
                    Log.w(TAG, "size mismatch: " + out);
                    return null;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            SQLiteDatabase db = SQLiteDatabase.openDatabase(
                    local.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            Log.i(TAG, "local db opened: " + local.getAbsolutePath()
                    + " size=" + local.length());
            return db;
        } catch (Throwable t) {
            Log.w(TAG, "open local db failed: " + t);
            if (errOut != null) {
                errOut.append("打开数据库副本失败: " + t.getMessage());
            }
            return null;
        }
    }

    // ==================== 体重 / 身体成分 ====================

    /**
     * 读取全部体重/身体成分记录（按时间升序）。
     * 优先读独立列（weight_item_record 的 weight/bmi/bodyFatRate/... 列），
     * 失败时回退 value JSON 解析。
     * @return 记录列表；失败返回 null（错误写入 errOut）
     */
    public static List<BmiItem> readWeights(SQLiteDatabase db, StringBuilder errOut) {
        // 方案 1：独立列（v3.58 真实结构，实测确认）
        List<BmiItem> items = readWeightsByColumns(db);
        if (items != null && !items.isEmpty()) {
            return items;
        }
        // 方案 2：value JSON（兼容旧版本）
        String[] variants = {
                "SELECT time, value FROM weight_item_record "
                        + "WHERE key='weight' AND isDeleted=0 ORDER BY time DESC LIMIT "
                        + MAX_ROWS,
                "SELECT time, value FROM weight_item_record "
                        + "WHERE isDeleted=0 ORDER BY time DESC LIMIT " + MAX_ROWS,
                "SELECT time, value FROM weight_item_record ORDER BY time DESC LIMIT "
                        + MAX_ROWS,
        };
        for (String sql : variants) {
            items = runSelectValue(db, sql, errOut);
            if (items != null) {
                break;
            }
        }
        if (items == null) {
            // 自适应：找包含 weight 的表名，尝试常见列组合
            Log.w(TAG, "weight_item_record 不可读，尝试自适应表发现");
            items = discoverWeightTable(db, errOut);
        }
        if (items == null) {
            return null;
        }
        // 恢复升序（读取时用 DESC LIMIT 只取最近 MAX_ROWS 条）
        java.util.Collections.reverse(items);
        return items;
    }

    /** 直接读 weight_item_record 的独立列（v3.58 实测结构） */
    private static List<BmiItem> readWeightsByColumns(SQLiteDatabase db) {
        if (db == null) {
            return null;
        }
        String sql = "SELECT time, weight, bmi, bodyFatRate, moistureRate, boneMass, "
                + "basalMetabolism, muscleMass, proteinRate, visceralFat "
                + "FROM weight_item_record WHERE key='weight' AND isDeleted=0 "
                + "ORDER BY time DESC LIMIT " + MAX_ROWS;
        List<BmiItem> items = new ArrayList<BmiItem>();
        try (Cursor c = db.rawQuery(sql, null)) {
            if (c == null || c.getCount() == 0) {
                return null;
            }
            while (c.moveToNext()) {
                BmiItem item = new BmiItem();
                item.time = c.getLong(0);
                item.weightKg = dbl(c, 1);
                item.bmi = dbl(c, 2);
                item.bodyFatRate = dbl(c, 3);
                item.waterPct = dbl(c, 4);
                item.boneKg = dbl(c, 5);
                item.bmrKcal = dbl(c, 6);
                item.muscleKg = dbl(c, 7);
                item.proteinRate = dbl(c, 8);
                item.visceralFat = dbl(c, 9);
                if (item.time > 0 && !item.isEmpty()) {
                    items.add(item);
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "columns variant failed: " + t.getMessage());
            return null;
        }
        return items.isEmpty() ? null : items;
    }

    private static Double dbl(Cursor c, int idx) {
        if (c.isNull(idx)) {
            return null;
        }
        double v = c.getDouble(idx);
        return (Double.isNaN(v) || Double.isInfinite(v)) ? null : v;
    }

    /** 自适应：遍历 sqlite_master 找表名含 weight 的表并猜测列 */
    private static List<BmiItem> discoverWeightTable(SQLiteDatabase db, StringBuilder errOut) {
        try {
            List<String> tables = new ArrayList<String>();
            try (Cursor c = db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' AND "
                            + "(name LIKE '%weight%' OR name LIKE '%body%' OR name LIKE '%user_bd%')"
                            + " ORDER BY name", null)) {
                while (c.moveToNext()) {
                    tables.add(c.getString(0));
                }
            }
            Log.i(TAG, "candidate tables: " + tables);
            for (String name : tables) {
                // 尝试常见列：time + value / time + weight
                String[] tries = {
                        "SELECT time, value FROM " + name + " ORDER BY time DESC LIMIT "
                                + MAX_ROWS,
                        "SELECT time, weight FROM " + name + " ORDER BY time DESC LIMIT "
                                + MAX_ROWS,
                };
                for (String sql : tries) {
                    List<BmiItem> items = runSelectValue(db, sql, errOut);
                    if (items != null) {
                        Log.i(TAG, "discovered weight table: " + name);
                        return items;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "discoverWeightTable failed: " + t);
        }
        if (errOut != null && errOut.length() == 0) {
            errOut.append("未找到体重数据表（请确认已使用体脂秤 S400 测量并同步到手表/健康 App）");
        }
        return null;
    }

    /** 执行 SELECT time,value 返回解析后的记录；失败返回 null */
    private static List<BmiItem> runSelectValue(SQLiteDatabase db, String sql, StringBuilder errOut) {
        if (db == null) {
            return null;
        }
        List<BmiItem> items = new ArrayList<BmiItem>();
        try (Cursor c = db.rawQuery(sql, null)) {
            if (c == null || c.getCount() == 0) {
                return null;
            }
            int idxTime = c.getColumnIndex("time");
            int idxValue = c.getColumnIndex("value");
            int idxWeight = c.getColumnIndex("weight");
            while (c.moveToNext()) {
                BmiItem item = new BmiItem();
                item.time = idxTime >= 0 ? c.getLong(idxTime) : 0L;
                String value = idxValue >= 0 ? c.getString(idxValue) : null;
                if (value == null && idxWeight >= 0) {
                    double w = c.getDouble(idxWeight);
                    item.weightKg = w > 0 ? w : null;
                    value = ""; // 已用 weight 列
                }
                if (value != null && !value.isEmpty()) {
                    try {
                        JSONObject j = new JSONObject(value);
                        parseBodyJson(j, item);
                        if (item.time == 0) {
                            item.time = j.optLong("time", 0);
                        }
                    } catch (JSONException e) {
                        Log.w(TAG, "value JSON 解析失败 time=" + item.time + ": " + e);
                        continue;
                    }
                }
                if (item.time > 0 && !item.isEmpty()) {
                    items.add(item);
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "sql variant failed: " + t.getMessage());
            return null;
        }
        if (items.isEmpty()) {
            return null;
        }
        // 记录实际键名（首次），便于排障与适配
        try (Cursor c = db.rawQuery(sql, null)) {
            if (c.moveToFirst()) {
                int idxValue = c.getColumnIndex("value");
                if (idxValue >= 0) {
                    String v = c.getString(idxValue);
                    if (v != null) {
                        logKeys(new JSONObject(v));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return items;
    }

    private static Double valueOrNull(JSONObject o, String key) {
        try {
            Object v = o.get(key);
            double d = (v instanceof Number)
                    ? ((Number) v).doubleValue()
                    : Double.parseDouble(String.valueOf(v));
            return (Double.isNaN(d) || Double.isInfinite(d)) ? null : d;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void logKeys(JSONObject j) {
        if (j == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        Iterator<String> it = j.keys();
        while (it.hasNext()) {
            if (sb.length() > 0) {
                sb.append(",");
            }
            sb.append(it.next());
        }
        Log.i(TAG, "weight value keys: " + sb);
    }

    /**
     * 解析体脂秤整条 JSON（键名宽匹配，大小写不敏感）。
     * 数值字段单位假设：kg / % / kcal/day / 等级；
     * 若“肌肉量”只有百分比则按 体重×百分比 换算为 kg。
     */
    private static void parseBodyJson(JSONObject j, BmiItem item) {
        item.weightKg = pick(j, "weight", "weight_kg", "weightkg");
        item.bmi = pick(j, "bmi");
        item.bodyFatRate = pick(j, "body_fat_rate", "bodyfatrate", "fat_rate", "fatrate", "fat");
        item.visceralFat = pick(j, "visceral_fat", "visceralfat", "visceral_fat_level",
                "visceral_fat_index", "vfl", "visceral");
        item.boneKg = pick(j, "bone", "bone_mass", "bonemass", "bone_rate", "bonerate",
                "bone_kg", "bonekg");
        // 水分率：实测键名 moisture_rate（S400）；兼容其它命名
        item.waterPct = pick(j, "moisture_rate", "moisturerate", "body_water_rate",
                "bodywaterrate", "water_rate", "waterrate", "water", "body_water");
        item.bmrKcal = pickBmr(j);
        item.proteinRate = pick(j, "protein_rate", "proteinrate", "protein");
        item.bodyScore = pick(j, "body_score", "bodyscore", "score");
        item.bodyAge = pick(j, "body_age", "bodyage", "age");

        // 肌肉量：可能是质量 kg 或百分比；骨骼肌质量亦优先
        Double muscleMass = pick(j, "muscle_mass", "musclemass", "muscle_kg", "musclekg",
                "muscle", "skeletal_muscle_mass", "skeletalmusclemass", "skeletal_muscle",
                "skeletalmuscle", "smm");
        Double muscleRate = pick(j, "muscle_rate", "musclerate", "muscle_percentage",
                "musclepercentage", "muscle_pct");
        if (muscleMass != null) {
            item.muscleKg = muscleMass;
        } else if (muscleRate != null && item.weightKg != null && item.weightKg > 0) {
            item.muscleKg = item.weightKg * muscleRate / 100.0;
        }
    }

    /** 按候选键名（小写比较）取数值；全不命中返回 null */
    private static Double pick(JSONObject j, String... keys) {
        Iterator<String> it = j.keys();
        String best = null;
        while (it.hasNext()) {
            String k = it.next();
            String lower = k.toLowerCase().replace("-", "_");
            for (String cand : keys) {
                if (lower.equals(cand.toLowerCase())) {
                    best = k;
                    break;
                }
            }
            if (best != null) {
                break;
            }
        }
        if (best == null) {
            return null;
        }
        return valueOrNull(j, best);
    }

    /** 基础代谢候选键 + 单位启发（大概率是 kcal/day；kJ/day 时换算） */
    private static Double pickBmr(JSONObject j) {
        Double v = pick(j, "bmr", "basal_metabolism", "basalmetabolism",
                "basal_metabolic_rate", "basalmetabolicrate", "metabolism",
                "metabolic_rate", "bmr_kcal", "bmrkcal");
        if (v == null) {
            return null;
        }
        if (v > 3000 && v < 50000) {
            // 疑似 kJ/day：除以 4.184 换算为 kcal
            return v / 4.184;
        }
        return v;
    }

    /** 按候选键名取字符串；全不命中返回 null */
    private static String pickStr(JSONObject j, String... keys) {
        Iterator<String> it = j.keys();
        while (it.hasNext()) {
            String k = it.next();
            for (String cand : keys) {
                if (k.equalsIgnoreCase(cand)) {
                    return j.optString(k, "");
                }
            }
        }
        return null;
    }

    // ==================== 身高 ====================

    /**
     * 读取小米侧当前身高（cm）；未知返回 0。
     * 数据源（v3.58 实测）：fitness_user.user_info_profile.height（单位 cm）。
     * 兜底：遍历 fitness_data 中含 height 列的表。
     */
    public static double readHeightCm(SQLiteDatabase userDb, SQLiteDatabase dataDb,
                                      StringBuilder errOut) {
        // 方案 1：user_info_profile（fitness_user 库，实测确认）
        if (userDb != null) {
            Double v = readHeightFromTable(userDb, "user_info_profile");
            if (v != null && v > 0) {
                Log.i(TAG, "height from user_info_profile = " + v + " cm");
                return normalizeHeightCm(v);
            }
        }
        // 方案 2：fitness_data 常见用户资料表
        if (dataDb != null) {
            String[] tables = {"user_profile", "user_profile_record", "profile",
                    "user_info", "user_info_record", "user_record", "profile_record"};
            for (String t : tables) {
                Double v = readHeightFromTable(dataDb, t);
                if (v != null && v > 0) {
                    Log.i(TAG, "height from " + t + " = " + v + " cm");
                    return normalizeHeightCm(v);
                }
            }
            // 方案 3：遍历含 height/weight/profile/user 的候选表
            Log.i(TAG, "height not in profile tables, scanning candidates");
            List<String> all = listTables(dataDb);
            if (all != null) {
                for (String t : all) {
                    if (t.contains("height") || t.contains("weight") || t.contains("profile")
                            || t.contains("user")) {
                        Double v = readHeightFromTable(dataDb, t);
                        if (v != null && v > 0) {
                            Log.i(TAG, "height from " + t + " = " + v + " cm");
                            return normalizeHeightCm(v);
                        }
                    }
                }
            }
        }
        return 0;
    }

    /** 从指定表读取最新一行 height 列（自动挑列名） */
    private static Double readHeightFromTable(SQLiteDatabase db, String table) {
        if (db == null) {
            return null;
        }
        try {
            // 1. 读表头找 height 列（PRAGMA table_info 也返回 rows）
            String col = null;
            boolean hasTime = false;
            try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
                while (c.moveToNext()) {
                    String name = c.getString(1);
                    if (name == null) {
                        continue;
                    }
                    String lower = name.toLowerCase();
                    if (lower.contains("height")) {
                        col = name;
                    } else if (lower.equals("time")) {
                        hasTime = true;
                    }
                }
            }
            if (col == null) {
                return null;
            }
            // 2. 取最新一条（优先 time 列排序，否则 rowid）
            String order = hasTime ? "time" : "rowid";
            String sql = "SELECT " + col + " FROM " + table + " ORDER BY " + order
                    + " DESC LIMIT 1";
            try (Cursor c = db.rawQuery(sql, null)) {
                if (c.moveToFirst()) {
                    if (c.isNull(0)) {
                        return null;
                    }
                    double v = c.getDouble(0);
                    if (v > 0) {
                        return v;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "readHeightFromTable(" + table + ") failed: " + t);
        }
        return null;
    }

    private static List<String> listTables(SQLiteDatabase db) {
        if (db == null) {
            return null;
        }
        List<String> tables = new ArrayList<String>();
        try (Cursor c = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null)) {
            while (c.moveToNext()) {
                String t = c.getString(0);
                if (t != null && !t.isEmpty() && Character.isLetter(t.charAt(0))) {
                    tables.add(t);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "listTables failed: " + t);
            return null;
        }
        return tables;
    }

    /** 身高单位归一：米/厘米/毫米 -> 厘米 */
    private static double normalizeHeightCm(double v) {
        if (v <= 0.1) {
            return 0;
        }
        if (v >= 0.3 && v <= 3.0) {
            return v * 100.0; // 米
        }
        if (v > 250) {
            return v / 10.0;  // 毫米
        }
        return v;             // 厘米
    }

    // ==================== 数据模型 ====================

    /** 单条体脂秤测量记录（单位已归一：kg / % / kcal/day / 等级） */
    public static final class BmiItem {
        public long time;          // epoch 秒
        public Double weightKg;    // 体重
        public Double bmi;         // BMI（无单位）
        public Double bodyFatRate; // 体脂率 %
        public Double muscleKg;    // 肌肉量 kg（百分比源已换算）
        public Double waterPct;    // 水分率 %
        public Double boneKg;      // 骨量 kg
        public Double bmrKcal;     // 基础代谢 kcal/day
        public Double visceralFat; // 内脏脂肪（等级）
        public Double proteinRate; // 蛋白质率 %（展示用）
        public Double bodyScore;   // 体测分（展示用）
        public Double bodyAge;     // 身体年龄（展示用）

        public boolean isEmpty() {
            return weightKg == null && bmi == null && bodyFatRate == null
                    && muscleKg == null && waterPct == null && boneKg == null
                    && bmrKcal == null && visceralFat == null;
        }
    }
}
