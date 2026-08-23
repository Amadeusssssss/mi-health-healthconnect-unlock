package com.mi.health.hcunlock;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.OutcomeReceiver;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import android.health.connect.HealthConnectException;
import android.health.connect.HealthConnectManager;
import android.health.connect.InsertRecordsResponse;
import android.health.connect.ReadRecordsRequest;
import android.health.connect.ReadRecordsRequestUsingFilters;
import android.health.connect.ReadRecordsResponse;
import android.health.connect.TimeInstantRangeFilter;
import android.health.connect.TimeRangeFilter;
import android.health.connect.datatypes.BasalMetabolicRateRecord;
import android.health.connect.datatypes.BodyFatRecord;
import android.health.connect.datatypes.BodyWaterMassRecord;
import android.health.connect.datatypes.BoneMassRecord;
import android.health.connect.datatypes.Device;
import android.health.connect.datatypes.HeightRecord;
import android.health.connect.datatypes.LeanBodyMassRecord;
import android.health.connect.datatypes.Metadata;
import android.health.connect.datatypes.Record;
import android.health.connect.datatypes.WeightRecord;
import android.health.connect.datatypes.units.Length;
import android.health.connect.datatypes.units.Mass;
import android.health.connect.datatypes.units.Percentage;
import android.health.connect.datatypes.units.Power;

/**
 * Health Connect framework API 桥接层（Android 14 / API 34+）。
 *
 * HCUnlock 应用自身声明 {@code android.permission.health.*} 运行时权限（见
 * AndroidManifest.xml），并在本应用进程内直接调用 framework 的
 * {@link HealthConnectManager}（API 34 起为公开 API，androidx
 * health-connect-client 在 API 34+ 上同样走这条路径）：
 *   - insertRecords(...)：按 clientRecordId 幂等 upsert（HC 会按
 *     clientRecordId + clientRecordVersion 去重，重复插入同一批不会产生重复记录）；
 *   - readRecords(...)：读取当前 HC 中最近一条身高记录，用于“身高不一致才写入”。
 *
 * 单位约定（小米体脂秤 → HC）：
 *   体重  kg        -> WeightRecord            (Mass, grams)
 *   体脂率 %        -> BodyFatRecord           (Percentage)
 *   肌肉量 kg       -> LeanBodyMassRecord      (Mass, grams；HC 无 MuscleMass 类型，
 *                        瘦体重(去脂体重)为最接近的官方类型)
 *   水分率 %        -> BodyWaterMassRecord     (Mass, grams = 体重*水分率/100)
 *   骨量  kg        -> BoneMassRecord          (Mass, grams)
 *   基础代谢 kcal/day -> BasalMetabolicRateRecord (Power, watts = kcal*4184/86400)
 *   身高  cm        -> HeightRecord            (Length, meters)
 *   BMI / 内脏脂肪  -> HC 无对应原生类型，不写入（由调用方记录日志）。
 *
 * 本类是模块中唯一直接引用 android.health.connect 的类，且所有 HC 调用点均受
 * {@link #isSupported(Context)} 保护 —— API < 34 的设备不会加载本类。
 */
public final class HcBridge {

    private static final String HC_PKG = "com.google.android.apps.healthdata";

    /** 体脂秤设备信息（写入 metadata，便于在 HC 中辨识来源） */
    private static final String DEVICE_MANUFACTURER = "Xiaomi";
    private static final String DEVICE_MODEL = "S400";

    /** 需要请求的全部权限（读写各 7 项，与 Manifest 声明一致） */
    public static final String[] REQUIRED_PERMS = {
            "android.permission.health.READ_HEIGHT",
            "android.permission.health.WRITE_HEIGHT",
            "android.permission.health.READ_WEIGHT",
            "android.permission.health.WRITE_WEIGHT",
            "android.permission.health.READ_BODY_FAT",
            "android.permission.health.WRITE_BODY_FAT",
            "android.permission.health.READ_LEAN_BODY_MASS",
            "android.permission.health.WRITE_LEAN_BODY_MASS",
            "android.permission.health.READ_BODY_WATER_MASS",
            "android.permission.health.WRITE_BODY_WATER_MASS",
            "android.permission.health.READ_BONE_MASS",
            "android.permission.health.WRITE_BONE_MASS",
            "android.permission.health.READ_BASAL_METABOLIC_RATE",
            "android.permission.health.WRITE_BASAL_METABOLIC_RATE",
    };

    private HcBridge() {
    }

    /** framework HC 是否可用：Android 14+ 且系统 HealthConnectManager 已注册 */
    public static boolean isSupported(Context context) {
        if (Build.VERSION.SDK_INT < 34) {
            return false;
        }
        return getManager(context) != null;
    }

    /** 是否已获得全部读写权限（HC 权限为运行时权限，未授予时写入会抛 ERROR_SECURITY） */
    public static boolean hasAllPerms(Context context) {
        for (String p : REQUIRED_PERMS) {
            if (context.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    /**
     * 打开系统 Health Connect 权限管理页（用户手动授权界面）。
     * @return 是否成功打开
     */
    public static boolean openPermissionPage(Activity activity) {
        try {
            Intent intent = new Intent(HealthConnectManager.ACTION_MANAGE_HEALTH_PERMISSIONS);
            intent.setPackage(HC_PKG);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
            return true;
        } catch (Throwable t) {
            XposedBridgeLog(t, "openPermissionPage");
        }
        try {
            Intent launch = activity.getPackageManager().getLaunchIntentForPackage(HC_PKG);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(launch);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ==================== 写入 ====================

    /** 同步阻塞式写入（内部使用 CountDownLatch 等待回调）。@return null=成功，否则为错误信息 */
    public static String insertRecords(Context context, List<Record> records) {
        HealthConnectManager mgr = getManager(context);
        if (mgr == null) {
            return "HealthConnectManager 不可用（需 Android 14+）";
        }
        if (records == null || records.isEmpty()) {
            return null;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> errorRef = new AtomicReference<String>();
        Executor executor = ExecutorsDirect.INSTANCE;
        try {
            mgr.insertRecords(records, executor, new OutcomeReceiver<InsertRecordsResponse, HealthConnectException>() {
                @Override
                public void onResult(InsertRecordsResponse response) {
                    latch.countDown();
                }

                @Override
                public void onError(HealthConnectException error) {
                    errorRef.set("HC 写入失败: " + describeException(error));
                    latch.countDown();
                }
            });
            if (!await(latch, 60)) {
                // 服务端配额排队中（超时无回调）：不静默当作成功，交由上层重试
                return "HC 写入等待超时（服务端配额排队中）";
            }
        } catch (Throwable t) {
            XposedBridgeLog(t, "insertRecords");
            return "HC 写入异常: " + t;
        }
        return errorRef.get();
    }

    // ==================== 读取 ====================

    /**
     * 读取指定时间范围内最近的一条记录。
     * @param cls        记录类型（如 HeightRecord.class / WeightRecord.class）
     * @param startSec   时间范围起点（epoch 秒）；0 表示不限
     * @return 最近一条记录；无记录返回 null；出错返回 null 并将错误写入 errOut
     */
    public static Record readLatest(Context context, Class<? extends Record> cls,
                                    long startSec, StringBuilder errOut) {
        HealthConnectManager mgr = getManager(context);
        if (mgr == null) {
            if (errOut != null) errOut.append("HealthConnectManager 不可用");
            return null;
        }
        try {
            ReadRecordsRequestUsingFilters.Builder builder;
            if (startSec > 0) {
                long endSec = startSec + 30L * 86400L; // 30 天窗口足够获取“当前”身高
                TimeRangeFilter filter = new TimeInstantRangeFilter.Builder()
                        .setStartTime(Instant.ofEpochSecond(startSec))
                        .setEndTime(Instant.ofEpochSecond(endSec))
                        .build();
                builder = new ReadRecordsRequestUsingFilters.Builder(cls)
                        .setTimeRangeFilter(filter);
            } else {
                builder = new ReadRecordsRequestUsingFilters.Builder(cls);
            }
            final ReadRecordsRequestUsingFilters<?> req = builder.build();
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<Record> resultRef = new AtomicReference<Record>(null);
            final AtomicReference<String> errorRef = new AtomicReference<String>(null);
            readRecordsRaw(mgr, req, new OutcomeReceiver<ReadRecordsResponse, HealthConnectException>() {
                @Override
                public void onResult(ReadRecordsResponse response) {
                    List<? extends Record> all = response.getRecords();
                    // response 已按时间倒序（最新在前），取第一条
                    if (all != null && !all.isEmpty()) {
                        resultRef.set(all.get(0));
                    }
                    latch.countDown();
                }

                @Override
                public void onError(HealthConnectException error) {
                    errorRef.set("HC 读取失败: " + describeException(error));
                    latch.countDown();
                }
            });
            await(latch, 10);
            if (errorRef.get() != null && errOut != null) {
                errOut.append(errorRef.get());
            }
            return resultRef.get();
        } catch (Throwable t) {
            XposedBridgeLog(t, "readLatest");
            if (errOut != null) {
                errOut.append("HC 读取异常: " + t);
            }
            return null;
        }
    }

    // ==================== Record 构造（幂等 clientRecordId） ====================

    public static HeightRecord makeHeight(long timeSec, double cm) {
        Metadata meta = baseMeta("mi_hcunlock_height_" + timeSec, 0, false);
        return new HeightRecord.Builder(meta, Instant.ofEpochSecond(timeSec),
                Length.fromMeters(cm / 100.0)).build();
    }

    public static WeightRecord makeWeight(long timeSec, double kg) {
        return new WeightRecord.Builder(baseMeta("mi_hcunlock_weight_" + timeSec, 0, true),
                Instant.ofEpochSecond(timeSec), Mass.fromGrams(kg * 1000.0)).build();
    }

    public static BodyFatRecord makeBodyFat(long timeSec, double percent) {
        return new BodyFatRecord.Builder(baseMeta("mi_hcunlock_body_fat_" + timeSec, 0, true),
                Instant.ofEpochSecond(timeSec), Percentage.fromValue(percent)).build();
    }

    /** 肌肉量 -> LeanBodyMass（HC 无 MuscleMass 类型，用去脂体重近似） */
    public static LeanBodyMassRecord makeLeanBodyMass(long timeSec, double kg) {
        return new LeanBodyMassRecord.Builder(baseMeta("mi_hcunlock_lean_mass_" + timeSec, 0, true),
                Instant.ofEpochSecond(timeSec), Mass.fromGrams(kg * 1000.0)).build();
    }

    /** 水分率(%) -> 水分质量(kg) = 体重(kg) * 水分率(%) / 100 */
    public static BodyWaterMassRecord makeBodyWaterMass(long timeSec, double weightKg, double waterPct) {
        double massKg = weightKg * waterPct / 100.0;
        return new BodyWaterMassRecord.Builder(baseMeta("mi_hcunlock_body_water_" + timeSec, 0, true),
                Instant.ofEpochSecond(timeSec), Mass.fromGrams(massKg * 1000.0)).build();
    }

    public static BoneMassRecord makeBoneMass(long timeSec, double kg) {
        return new BoneMassRecord.Builder(baseMeta("mi_hcunlock_bone_mass_" + timeSec, 0, true),
                Instant.ofEpochSecond(timeSec), Mass.fromGrams(kg * 1000.0)).build();
    }

    /** 基础代谢 kcal/day -> watts（1 kcal = 4184 J，1 天 = 86400 s） */
    public static BasalMetabolicRateRecord makeBasalMetabolicRate(long timeSec, double kcalPerDay) {
        double watts = kcalPerDay * 4184.0 / 86400.0;
        return new BasalMetabolicRateRecord.Builder(
                baseMeta("mi_hcunlock_bmr_" + timeSec, 0, true),
                Instant.ofEpochSecond(timeSec), Power.fromWatts(watts)).build();
    }

    // ==================== Record 取值 ====================

    /** 换算身高记录 -> 厘米；非 HeightRecord 返回 -1 */
    public static double heightCmOf(Record r) {
        if (r instanceof HeightRecord) {
            return ((HeightRecord) r).getHeight().getInMeters() * 100.0;
        }
        return -1;
    }

    public static double weightKgOf(Record r) {
        if (r instanceof WeightRecord) {
            return ((WeightRecord) r).getWeight().getInGrams() / 1000.0;
        }
        return -1;
    }

    // ==================== 内部工具 ====================

    private static HealthConnectManager getManager(Context context) {
        try {
            return context.getSystemService(HealthConnectManager.class);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 基础 Metadata：去重 clientRecordId（起止/值变化时可升级 version），记录来源设备 */
    private static Metadata baseMeta(String clientRecordId, long version, boolean scale) {
        Metadata.Builder b = new Metadata.Builder()
                .setClientRecordId(clientRecordId)
                .setClientRecordVersion(version)
                .setRecordingMethod(Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED);
        if (scale) {
            b.setDevice(new Device.Builder()
                    .setManufacturer(DEVICE_MANUFACTURER)
                    .setModel(DEVICE_MODEL)
                    .setType(Device.DEVICE_TYPE_SCALE)
                    .build());
        }
        return b.build();
    }

    private static boolean await(CountDownLatch latch, long timeoutSec) {
        try {
            return latch.await(timeoutSec, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 绕过 readRecords 的通配符捕获泛型推断（raw 调用，运行时语义不变） */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void readRecordsRaw(HealthConnectManager mgr, ReadRecordsRequest req,
                                       OutcomeReceiver receiver) {
        mgr.readRecords(req, ExecutorsDirect.INSTANCE, receiver);
    }

    /** HC 错误码转可读信息 */
    private static String describeException(HealthConnectException e) {
        int code = e.getErrorCode();
        switch (code) {
            case HealthConnectException.ERROR_SECURITY:
                return "权限不足（ERROR_SECURITY）—— 请在 HC 权限页授权后在同步";
            case HealthConnectException.ERROR_RATE_LIMIT_EXCEEDED:
                return "触发速率限制（ERROR_RATE_LIMIT_EXCEEDED）";
            case HealthConnectException.ERROR_DATA_SYNC_IN_PROGRESS:
                return "HC 正在同步中（ERROR_DATA_SYNC_IN_PROGRESS），稍后重试";
            case HealthConnectException.ERROR_INVALID_ARGUMENT:
                return "数据参数非法（ERROR_INVALID_ARGUMENT）";
            case HealthConnectException.ERROR_UNSUPPORTED_OPERATION:
                return "类型不受支持（ERROR_UNSUPPORTED_OPERATION）";
            default:
                return "错误码 " + code + " (" + e.getMessage() + ")";
        }
    }

    private static void XposedBridgeLog(Throwable t, String where) {
        android.util.Log.w("HCUnlockBody", "HcBridge " + where + " failed: " + t);
    }

    /** 直接使用的直通 Executor（不需要线程池） */
    private static final class ExecutorsDirect {
        static final Executor INSTANCE = new Executor() {
            @Override
            public void execute(Runnable command) {
                command.run();
            }
        };
    }
}
