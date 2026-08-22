# HCUnlock — 小米运动健康 Health Connect 解锁（LSPosed 模块）

[![Release](https://img.shields.io/github/v/release/Blade-gen/mi-health-healthconnect-unlock?label=Release)](https://github.com/Blade-gen/mi-health-healthconnect-unlock/releases/latest)
[![CI](https://github.com/Blade-gen/mi-health-healthconnect-unlock/actions/workflows/build-release.yml/badge.svg)](https://github.com/Blade-gen/mi-health-healthconnect-unlock/actions/workflows/build-release.yml)
[![License](https://img.shields.io/github/license/Blade-gen/mi-health-healthconnect-unlock)](LICENSE)

在**中国大陆区域**解锁小米运动健康（`com.mi.health`）的 **Health Connect** 同步，
**不改动区域设置**——大陆服务器、国行手表连接等其它逻辑完全保持原样。

> 适用目标：小米运动健康 v3.58.0（versionCode 358000，国行版）。

---

## 下载

从 [Releases](../../releases/latest) 获取最新构建（由 GitHub Actions 在打 `v*` tag 时自动编译签名发布）：

| 文件 | 说明 |
|---|---|
| `HCUnlock.apk` | LSPosed 模块（区域门控解锁 + 同步放行） |
| `HCUnlock-PermAutogrant.zip` | 可选：root 开机模块（自动补授 `android.permission.health.*` 权限，解决国行 HyperOS 重启后 HC 授权丢失） |

---

## 目录

- [工作原理](#工作原理)
- [实测验证](#实测验证)
- [下载](#下载)
- [模块说明](#模块说明)
- [构建](#构建)
- [安装与启用](#安装与启用)
- [如何确认生效](#如何确认生效)
- [已知边界](#已知边界)
- [贡献](#贡献)
- [项目结构](#项目结构)

---

## 工作原理

App 的区域判定核心：`RegionExtKt.isInland(RegionManager)`
（`com.xiaomi.fitness.login.export.RegionExtKt`，静态方法，返回
`currentRegion == "cn"`），全应用共有 **81 处调用**（服务器 URL、设备绑定、
课程展示、反馈页……）。因此模块**不做全局改动**，只精确放行 Health Connect
的两处区域门控：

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

### 门控 2：数据同步（:device 进程）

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

## 实测验证

已在本机真机（HyperOS 15，KernelSU + 经典 LSPosed）上部署并在线验证：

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

## 模块说明

- 包名：`com.mi.health.hcunlock`（独立应用，与目标应用无关）
- Hook 逻辑集中在 [HcUnlock.java](module/src/java/com/mi/health/hcunlock/HcUnlock.java)
  （入口门控 + 同步门控 + 尽力而为的授权状态捕获），全部通过
  `XposedBridge.log("[HCUnlock] ...")` 输出可检索日志
- 配套界面（`MainActivity`，Material Design）：
  - 「HC 授权状态」卡片：已授权 / 未授权 / 未检测到，并显示授权权限数（x/y 项）
  - 快捷按钮：「打开 Health Connect」「打开小米运动健康」
  - 状态检测：Android 11+ 包可见性会拦截宿主→模块的跨进程调用
    （Provider / 显式广播 / Activity 均被系统丢弃），MIUI/HyperOS 下改为
    **root 直查**（需在 KernelSU 中给 HCUnlock 授予 Root 权限）：
    `dumpsys package com.mi.health` 解析 `android.permission.health.*` 授权数、
    LSPosed 日志读取 Hook 加载进程与同步放行次数；无 root 时回退缓存的钩子状态
- `assets/xposed_init` 指向入口 `com.mi.health.hcunlock.MainHook`
- Manifest 声明 `xposedmodule=true`、`xposedscope=com.mi.health`

## 构建

发布用 **GitHub Actions 自动构建**（见 `.github/workflows/build-release.yml`）：
打 `v*` tag 即自动编译、签名并发布到 Releases（含 LSPosed 模块 APK 与
`HCUnlock-PermAutogrant.zip`）。

本地构建（Windows，需自备工具链）：

```powershell
# 依赖：
#   android-sdk\platforms\android-35\android.jar   —— Android 35 平台（可从 dl.google.com 下载）
#   android-sdk\build-tools\35.0.0\                —— aapt2 / d8 / apksigner / zipalign
#   toolchain\xposed-api-82.jar                    —— Xposed API 82（编译期）
#   JDK 8+（本机为 JDK 17）

powershell -ExecutionPolicy Bypass -File build.ps1
# 产物：module\out\HCUnlock-v1.2.0.apk（自动生成签名密钥 hcunlock.keystore）
```

## 安装与启用

1. 安装模块：`adb install -r module\out\HCUnlock-v1.2.0.apk`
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

> 本机调试时的无 Manager 启用方式（仅供参考）：
> 向 `/data/adb/lspd/config/modules_config.db` 写入
> `modules_state(module_pkg_name, user_id=0, enabled=1, scope_request_blocked=0)`
> 与 `scope(module_pkg_name, app_pkg_name='com.mi.health', user_id=0)` 后重启设备。
> 详见 `toolchain/SqliteTool.java`（jbang + sqlite-jdbc 操作）。

## 如何确认生效

```bash
# 重启应用后（:device 进程会在启动时同步一次）：
adb shell "logcat -d | grep HealthConnectComponent | tail"
# 期望： init hc info:false - cn - true   （而非 "main land do not use health connect!!"）
```

## 全量同步历史数据（v1.2.0）

正常情况下，HC 同步只会在 `:device` 进程启动或每日数据变化时自动执行，且应用
自身只处理同步队列（`health_connect_sync_info`）里最近 7 天（`RECORD_MAX_LIFETIME`）
的记录——**从未入队的历史数据（如首次授权 HC 之前的数据）永远不会被同步**。

HCUnlock 配套界面的「快捷操作」提供 **全量同步历史数据** 一键补全：

1. 界面以 root 身份向 `com.mi.health` 数据目录写入触发请求
   （`files/hcunlock/sync.req`，内容 `full`；MIUI 包可见性限制下唯一可靠通道）；
2. 模块内 `ManualSync` 守护线程（仅运行于 `:device` 进程）读到请求后：
   - **镜像入队**：把 `hr_record` / `step_record` / `spo2_record` / `calorie_record` /
     `sleep_segment` 中「不存在于同步队列（按主键 `uid,dataType,type,sid,key,time`）」
     的历史行 `INSERT OR IGNORE` 补进队列（`status=0`），同时修复心率快照的
     `date_time` → `time` 键（否则 HC SDK 整批校验失败）；
   - **分批回填**：同步钩子把 `HealthConnectSyncDao.getUnSyncedListByTimeRange` /
     `getSyncedByTypeAndTimeRange` 的查询窗口动态覆盖为当前批 `[cursor, cursor+7天]`，
     逐批调用 `checkAndStartSync()` → `syncDailyRecords(["step","hr","spo2","calorie","sleep"])`，
     避免百万行数据一次性加载导致 OOM；已同步批次落库后推进下一批；
3. 状态卡的「同步进度」行实时显示当前类型与推进到的时间点（读取 LSPosed 日志）；
   批处理可中断续跑（已同步记录持久化，重复触发幂等）。

> 前置条件：
> - 在 KernelSU / Magisk 管理器的「超级用户」中授予 HCUnlock Root 权限；
> - 小米运动健康至少打开过一次（确保 `:device` 进程已加载模块且守护线程启动）。

> 调试/局部验证：向 `sync.req` 写入 `full:<startSec>:<endSec>` 可只同步指定时间范围。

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
- **全量同步规模**：源库历史可达百万级行（心率约 70 万/年），全量按 7 天窗口分批，
  通常需要数小时；期间请保持小米运动健康运行，中断后可继续（幂等）；
- **心率快照缺陷**：手环每天 08:00 会写入一条以 `date_time` 为键（而非 `time`）
  的心率快照，会导致心率批处理失败。全量镜像时模块会自动把 `date_time` 修正为
  `time`；若模块未运行时该坏记录再次出现，需先手动修正
  `hr_record` / `health_connect_sync_info` 中的 `"date_time"` → `"time"` 再同步；
- 若小米运动健康升级后代码变化导致 Hook 失效，检查
  `logcat -d | grep HCUnlock` 中的 failed 日志并按新版本重新适配；
- 卸载 LSPosed 模块即完全恢复原状（模块不做任何持久化改动）；
  卸载 root 开机模块（删除 `/data/adb/modules/hcunlock_perm`）后，授权恢复默认行为
  （重启后丢失）。

---

## 贡献

欢迎提交 Issue / PR。基本约定：

- **Hook 目标**随小米运动健康版本变化，改动前先在真机验证目标类与方法签名
  （参考 `module/src/java/com/mi/health/hcunlock/HcUnlock.java` 的注释与日志）；
- 所有 Hook 必须**精确作用域**：能按调用栈匹配就不要全局改，保持大陆服务器与
  国行设备逻辑不变；
- 提交信息建议 `fix:` / `feat:` / `docs:` / `ci:` 前缀；
- 新增或修改 CI 构建流程后，本地先 `bash -n` 检查脚本、再验证 workflow；
- **不要提交**：逆向产物（`reverse/`、目标 APK）、本机工具链（`android-sdk/`）、
  构建产物（`module/out/`、`*.zip`）、任何密钥（`*.keystore`、`ci_secrets/`）——
  详见 `.gitignore`；
- 发布流程：合并到 `master` 后打 `v*` tag，GitHub Actions 自动构建并发布 Release
  （见 `.github/workflows/build-release.yml`）。

---

## 项目结构

```
health/
├── module/                       # LSPosed 模块源码
│   ├── AndroidManifest.xml
│   ├── assets/xposed_init
│   ├── res/                       # Material Design 配套界面资源（布局/主题/图标）
│   └── src/java/com/mi/health/hcunlock/
│       ├── MainHook.java         # 入口（IXposedHookLoadPackage）
│       ├── HcUnlock.java         # 区域门控 Hook 的实现 + 状态回传
│       ├── ManualSync.java       # 手动同步历史数据（:device 守护线程）
│       ├── MainActivity.java     # 配套界面：HC 授权状态 + 快捷打开 HC
│       ├── HcStatus.java         # 状态持久化（SharedPreferences）
│       ├── HookStatusReceiver.java / StatusSinkActivity.java  # 备选回传通道
│       └── SuStatus.java         # root 直查 dumpsys/logcat（MIUI 下回传通道被拦截）
├── perm_module/                  # 可选：root 开机补授权限模块（Magisk/KernelSU）
│   ├── module.prop               # 模块元数据
│   ├── service.sh                # 开机后对 com.mi.health 执行 pm grant
│   └── uninstall.sh              # 卸载清理
├── build.ps1                     # 本地一键构建脚本（Windows）
├── .github/workflows/            # GitHub Actions：打 tag 自动构建并发布 Release
└── toolchain/
    └── xposed-api-82.jar         # 编译期 Xposed API（CI/本地构建共用）
```

> 仓库不含逆向产物（反编译输出、目标 APK）与本机工具链（android-sdk），
> 均已通过 `.gitignore` 排除；CI 在构建时自动下载所需工具。
> 调试用 SQLite 工具 `toolchain/SqliteTool.java` 已随仓库提供（jbang 运行）。