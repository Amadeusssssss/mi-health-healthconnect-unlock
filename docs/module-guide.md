# HCUnlock 模块指南

本指南涵盖 LSPosed 模块与配套 HCUnlock 应用的**工作原理、安装启用、实测验证、
身体成分同步与已知边界**。快速上手与文档索引见仓库根 [README](../README.md)。

> 适用目标：小米运动健康 v3.58.0（versionCode 358000，国行版）。

## 目录

- [工作原理](#工作原理)
  - [门控 1：入口（主进程）](#门控-1入口主进程)
  - [门控 2：数据同步（device 进程）](#门控-2数据同步device-进程)
  - [门控 3：授权持久化（开机自动恢复，配合 root 模块）](#门控-3授权持久化开机自动恢复配合-root-模块)
- [安装与启用](#安装与启用)
  - [可选：安装开机自动补授权限的 root 模块](#可选安装开机自动补授权限的-root-模块)
- [如何确认生效](#如何确认生效)
- [实测验证](#实测验证)
- [身体成分同步（体脂秤数据 → Health Connect）](#身体成分同步体脂秤数据--health-connect)
- [本地构建](#本地构建)
- [已知边界](#已知边界)
- [历史数据迁移](#历史数据迁移)

---

## 工作原理

App 的区域判定核心：`RegionExtKt.isInland(RegionManager)`
（`com.xiaomi.fitness.login.export.RegionExtKt`，静态方法，返回
`currentRegion == "cn"`），全应用共有 **81 处调用**（服务器 URL、设备绑定、
课程展示、反馈页……）。因此模块**不做全局改动**，只精确放行 Health Connect
的两处区域门控。

> 目标：在**中国大陆区域**解锁小米运动健康（`com.mi.health`）的 **Health Connect**
> 同步，**不改动区域设置**——大陆服务器、国行手表连接等其它逻辑完全保持原样。

### 门控 1：入口（主进程）

数据管理页 `AuthConfigListAdapter.convertAuthConfigListToUiModelList()`
仅在 `MineUtil.isGlobalRegion()` 为 `true` 时调用
`addHealthConnectToUiModelIfNeeded()` 展示「Health Connect」条目；
`AuthConfigListActivity` 的 onResume 也依赖同一判断。

注意：`MineUtil.isGlobalRegion()` 返回的是**类加载时缓存的静态布尔值**
（`isGlobalRegion = !RegionExtKt.isInland(...)`），所以不能只 Hook `isInland`，
必须直接 Hook `MineUtil.isGlobalRegion()` 方法本身：

```java
findAndHookMethod(findClass("com.xiaomi.fitness.util.MineUtil", cl),
        "isGlobalRegion",
        beforeHookedMethod -> param.setResult(Boolean.TRUE));
```

`isGlobalRegion()` 全应用仅有 4 处调用（都在该数据管理页代码里），
Hook 它不会影响任何其它界面。

### 门控 2：数据同步（`:device` 进程）

`HealthConnectComponent$checkAndStartSync$1.invokeSuspend()`：

```java
boolean zIsInland = RegionExtKt.isInland(RegionExtKt.getInstance(companion));
boolean zIsHealthConnectInstalled = ...isHealthConnectInstalled(...);
Logger.i(TAG, "init hc info:" + zIsInland + " - " + currentRegion + " - " + installed);
if (zIsInland || !zIsHealthConnectInstalled) {
    Logger.i(TAG, "main land do not use health connect!!");
    return;   // ← 跳过 HC 数据同步
}
...updateTriggersIfNeeded → syncDailyRecords(step,hr,spo2,calorie,sleep) → syncReport()...
```

该任务注册在 `:device` 进程初始化时执行（ComponentTask
`("health_connect", 5, "checkAndStartSync", false, ":device")`）。

因此 Hook `RegionExtKt.isInland()`，**仅当调用栈来自
`com.xiaomi.fitness.repo.healthconnect.HealthConnectComponent`** 时返回 `false`：

```java
findAndHookMethod(regionExtKt, "isInland", regionManager,
        beforeHookedMethod -> {
            if (calledFromHealthConnect()) param.setResult(Boolean.FALSE);
        });

// calledFromHealthConnect(): 遍历 Thread.currentThread().getStackTrace()，
// 匹配类名前缀 "com.xiaomi.fitness.repo.healthconnect.HealthConnectComponent"
```

其余 80 处 `isInland()` 调用（NFC、反馈、课程、服务器地址、设备绑定、
`IncrementalSyncController` 等）调用栈均不含 HealthConnect 前缀，
返回值保持原值——**大陆区域行为不变**。

### 门控 3：授权持久化（开机自动恢复，配合 root 模块）

**现象**：在国行 HyperOS 上，每次重启设备后 Health Connect 授权会丢失，
`hasHealthConnectAuthed()` 返回 `false`，入口重新显示引导页，需要再次授权。

**根因（已实证）**：

- 应用的授权判断 `HealthConnectUtils.hasHealthConnectAuthed(context)`
  → `PermissionController.getGrantedPermissions()`；
- 该实现位于 `androidx.health.connect.client.impl.HealthConnectClientUpsideDownImpl`，
  **并不读取 HC 数据库**，而是遍历应用清单声明的 `android.permission.health.*`
  权限，只返回那些 `FLAG_PERMISSION_GRANTED` 置位的权限；
- 这些权限带 `ONE_TIME` 标志，**HyperOS 不将其持久化**（真机上
  `runtime-permissions.xml` 甚至不存在），因此每次重启都被清零；
- 实测 `dumpsys package com.mi.health`：
  - 授权后 `granted=true` 共 **10** 项 → 重启后变为 **0**（全部 `granted=false`）；
- 而平台 HC 数据库授权本身并未丢失
  （`/data/system_ce/0/healthconnect/healthconnect.db` 的
  `application_info_table` 中 `com.mi.health` 授权记录在重启前后 MD5 保持一致）。

**修复**：由于 `com.mi.health` 进程本身无 su 权限，无法在应用内提权补授，
故提供一个 **root 开机模块** `perm_module/`（Magisk / KernelSU 通用结构），
在每次开机 `sys.boot_completed=1` 后自动对 `com.mi.health` 执行
`pm grant` 补授全部 11 项 `android.permission.health.*` 权限。
这样重启后授权自动恢复，入口直接进入授权管理页，无需再手动走一遍授权。

```sh
GRANT android.permission.health.WRITE_HEART_RATE
GRANT android.permission.health.WRITE_SLEEP
GRANT android.permission.health.WRITE_SPEED
GRANT android.permission.health.WRITE_STEPS
GRANT android.permission.health.WRITE_OXYGEN_SATURATION
GRANT android.permission.health.WRITE_DISTANCE
GRANT android.permission.health.WRITE_EXERCISE_ROUTE
GRANT android.permission.health.WRITE_ELEVATION_GAINED
GRANT android.permission.health.WRITE_ACTIVE_CALORIES_BURNED
GRANT android.permission.health.WRITE_EXERCISE
GRANT android.permission.health.READ_EXERCISE_ROUTES
```

> 说明：`pm grant` 对 `android.permission.health.*` 运行时权限有效（实测可恢复
> `granted=true`）。boot 模块在应用进程之外以 root 运行，因此不依赖
> `com.mi.health` 的 su 授权。

---

## 安装与启用

1. 安装模块：`adb install -r module\out\HCUnlock-<版本>.apk`（文件名由构建生成）
2. 在 LSPosed（LSPatch 不适用）中启用模块，并把作用域勾选
   `com.mi.health`；**重启**（经典 LSPosed 的 `lspd` 守护进程缓存配置，
   必须重启框架或设备后生效）。
3. 打开小米运动健康 → 「我的 → 设置 → 三方数据管理」，
   出现「Health Connect」入口即可授权使用。

> 配套界面自动检测 HC 授权状态需要 root（在 KernelSU / Magisk 管理中给
> HCUnlock 授权）；未授权时状态卡显示「未检测到」，其余功能不受影响。

### 可选：安装开机自动补授权限的 root 模块

若你的设备存在「重启后 Health Connect 授权丢失」的现象（国行 HyperOS 常见），
安装本仓库提供的 root 开机模块，让授权在每次开机后自动恢复：

```powershell
# 把 perm_module 目录整体推送到设备并安装到 Magisk/KernelSU 模块目录
adb push perm_module\module.prop  /data/local/tmp/hcunlock_perm/module.prop
adb push perm_module\service.sh   /data/local/tmp/hcunlock_perm/service.sh
adb push perm_module\uninstall.sh /data/local/tmp/hcunlock_perm/uninstall.sh
adb shell "su -c 'mkdir -p /data/adb/modules/hcunlock_perm \
  && cp /data/local/tmp/hcunlock_perm/* /data/adb/modules/hcunlock_perm/ \
  && chmod 755 /data/adb/modules/hcunlock_perm/service.sh \
  && chmod 755 /data/adb/modules/hcunlock_perm/uninstall.sh \
  && sync'"
# 重启设备后生效（service.sh 在开机时自动对 com.mi.health 执行 pm grant）
```

> 直接在 Magisk App 或 KernelSU 管理器中以「从本地安装」选中打包好的
> `perm_module.zip` 亦可。开机后模块日志写入
> `/data/adb/modules/hcunlock_perm/autogrant.log`。

> 本地调试时的无 Manager 启用方式（仅供参考）：
> 向 `/data/adb/lspd/config/modules_config.db` 写入
> `modules_state(module_pkg_name, user_id=0, enabled=1, scope_request_blocked=0)`
> 与 `scope(module_pkg_name, app_pkg_name='com.mi.health', user_id=0)` 后重启设备。
> 详见 `toolchain/SqliteTool.java`（jbang + sqlite-jdbc 操作）。

---

## 如何确认生效

```bash
# 重启应用后（:device 进程会在启动时同步一次）：
adb shell "logcat -d | grep HealthConnectComponent | tail"
# 期望： init hc info:false - cn - true   （而非 "main land do not use health connect!!"）
```

---

## 实测验证

已在真机（HyperOS 15，KernelSU + 经典 LSPosed）上部署并在线验证：

### 门控 2（同步）· `:device` 进程 LSPosed 日志

```
23:09:06.313 [HCUnlock] RegionExtKt.isInland() -> false (Health Connect sync flow)
23:09:06.321 HealthConnectComponent: init hc info:false - cn - true
```

- `isInland=false`：Hook 生效，同步门控放行；
- `cn`：**区域设置未被改动**（大陆服务器不受影响）；
- 不再出现 `main land do not use health connect!!`，`:device` 进入
  `updateTriggersIfNeeded → syncDailyRecords → syncReport` 实际同步流程。

### 门控 1（入口）· 主进程 LSPosed 日志 + UI

```
23:10:04.541 [HCUnlock] MineUtil.isGlobalRegion() -> true (Health Connect entry unlocked)
```

打开「设置 → 三方数据管理」，UI 层级新增：

```
数据来源：Zepp Life
分享服务：Health Connect   ← 解锁出现
         微信 / 支付宝
```

### 稳定性

Hook 后 `com.mi.health`、`:device`、`:widgetProvider` 三个进程正常运行，
无 FATAL/AndroidRuntime 崩溃记录。

### 授权持久化（root 模块开机自动补授）

开机后无需任何手动操作，`perm_module` 的 `service.sh` 自动对
`com.mi.health` 执行 `pm grant`（见模块日志）：

```
2026-08-22 00:13:30 granted android.permission.health.WRITE_HEART_RATE
2026-08-22 00:13:30 granted android.permission.health.WRITE_SLEEP
...
2026-08-22 00:13:31 autogrant done
```

重启后 `dumpsys package com.mi.health` 中 11 项健康权限全部 `granted=true`，
打开 HC 入口直接进入 `HealthConnectAuthedPermissionsActivity`（授权管理页），
不再进入引导页：

- 门控 1（入口）：`MineUtil.isGlobalRegion() -> true`，Health Connect 条目显示 ✓
- 门控 2（同步）：`RegionExtKt.isInland() -> false`（仅 HC 调用栈），`init hc info:false - cn - true` ✓
- 门控 3（授权）：开机自动补授，重启后 `hasHealthConnectAuthed()=true` ✓

---

## 身体成分同步（体脂秤数据 → Health Connect）

HCUnlock 现在可以把小米体脂秤（如 S400，需数据已同步到小米运动健康手机端）测得
的身体成分写入 Health Connect：

- **同步数据**：体重、体脂率、肌肉量、水分率、骨量、基础代谢 → 写入 HC 原生类型
  （`WeightRecord` / `BodyFatRecord` / `LeanBodyMassRecord` / `BodyWaterMassRecord` /
  `BoneMassRecord` / `BasalMetabolicRateRecord`）；
  **BMI 与内脏脂肪** HC 没有对应数据类型，保留在小米侧（界面日志会提示跳过）；
- **身高规则**：读取小米运动健康内身高与 HC 中最近一条身高记录比对，一致
  （差 ≤ 1cm）则不写入；不一致（或 HC 无记录）才写入（`HeightRecord`）；
- **同步时机**：
  - 手动：界面「同步身体数据（全量历史）」按钮，一键补全全部可读取的历史记录；
  - 自动：开启「自动同步」开关后，界面在前台时每 30 秒检测一次小米库中的新记录
    （体脂秤上秤后数据落库即为"数据变更"检测点，作为无法精确判断上秤瞬间的
    fallback），检出即增量写入；
- **实现**：`BodyCompositionSync`（编排）+ `MiDbReader`（root 复制小米数据库三件套
  `fitness_data(+wal+shm)` 到应用私有目录后用系统 `SQLiteDatabase` 只读查询，
  不依赖 Termux/sqlite3；表结构与 JSON 键名自适应）+ `HcBridge`（HC framework API
  调用，仅 Android 14+）。所有写入使用固定 `clientRecordId`
  （`mi_hcunlock_<type>_<epochSec>`），HC 侧按 clientRecordId 去重，重复同步幂等；
- **批量写入**：实测 HC 服务端 API 调用配额约 40 次/分钟（超限请求在服务端排队），
  故按 **100 条记录/次** 合并插入，限流时等待 60s 重试，
  每批落盘 cursor 支持断点续传；
- **权限**：HCUnlock 自身声明并请求 `android.permission.health.{READ,WRITE}_{HEIGHT,
  WEIGHT,BODY_FAT,LEAN_BODY_MASS,BODY_WATER_MASS,BONE_MASS,BASAL_METABOLIC_RATE}`
  共 14 项运行时权限，并声明 `VIEW_PERMISSION_USAGE` + `HEALTH_PERMISSIONS`
  intent-filter（Android 15 读取 health.* 数据的必需声明）；
  `perm_module`（root 开机模块）开机时会对 HCUnlock 自动 `pm grant` 以上权限
  （与 com.mi.health 的 11 项补授合并执行）；无 root 时界面引导到 HC 权限页授权；
- **进度条**：界面提供同步进度条（条数 x/y）与完成/失败提示。

> 注意：身体成分写入由 HCUnlock **应用进程**直接调用 framework HC API（需
> Android 14+ 且手机已安装 Health Connect）。历史数据（心率/步数/卡路里/睡眠/运动等）
> 由模块解锁后的小米运动健康自身在 `:device` 启动或数据变化时自动回填 Health Connect，
> 本模块 v1.3.0 起不再提供历史数据补同步功能。
>
> 若 HC 数据库已丢失/重建，历史数据需要一次性迁回，请使用仓库内的
> **历史数据迁移脚本**（见 [迁移指南](migration-guide.md)）。

---

## 本地构建

发布用 **GitHub Actions 自动构建**（见 `.github/workflows/build-release.yml`）：
打 `v*` tag 即自动编译、签名并发布到 Releases（含 LSPosed 模块 APK 与
`HCUnlock-PermAutogrant.zip`）。

本地构建（Windows，需自备工具链）：

```powershell
# 依赖：
#   android-sdk\platforms\android-35\android.jar   —— Android 35 平台（可从 dl.google.com 下载）
#   android-sdk\build-tools\35.0.0\                —— aapt2 / d8 / apksigner / zipalign
#   toolchain\xposed-api-82.jar                    —— Xposed API 82（编译期）
#   JDK 8+（笔者为 JDK 17）

powershell -ExecutionPolicy Bypass -File build.ps1
# 产物：module\out\HCUnlock-<版本>.apk（自动生成签名密钥 hcunlock.keystore）
```

---

## 已知边界

- 需要系统已安装 Health Connect（`com.google.android.apps.healthdata`）且
  Android 8.0+（`isHealthConnectSupported()` 要求 SDK ≥ 28）；
- 首次进入「Health Connect」入口会走授权引导（`HealthConnectIntroductionActivity`）；
  若开启了 root 开机补授模块，则重启后授权自动恢复、不会再进引导页；
- **授权丢失加固**：`hasHealthConnectAuthed()` 判断的是系统的
  `android.permission.health.*` 运行时权限（带 `ONE_TIME` 标志），
  在国行 HyperOS 上重启会清零。根因与「权限是真正由系统授予、覆盖不了」无关，
  模块本身（LSPosed，运行在应用进程内、无 su）无法提权补授，故依赖
  `perm_module`（root 开机模块）在开机后 `pm grant` 恢复。若不带该 root 模块，
  授权仍会在每次重启后丢失（需每次手动重新授权）；
- 若小米运动健康升级后代码变化导致 Hook 失效，检查
  `logcat -d | grep HCUnlock` 中的 failed 日志并按新版本重新适配；
- 卸载 LSPosed 模块即完全恢复原状（模块不做任何持久化改动）；
  卸载 root 开机模块（删除 `/data/adb/modules/hcunlock_perm`）后，授权恢复默认行为
  （重启后丢失）。

---

## 历史数据迁移

当 HC 数据库丢失 / 损坏重建后，小米运动健康的**历史数据**（心率 / 步数 / 睡眠 /
血氧 / 运动等）由仓库提供的 `toolchain/migrate.js` 一次性迁回 HC 本地库。
**直接修改 `healthconnect.db` 的风险、限流等设计取舍与回滚方法详见
[迁移指南](migration-guide.md)。**
