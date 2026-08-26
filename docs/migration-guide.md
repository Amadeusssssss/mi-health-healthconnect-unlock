# 小米运动健康 → Health Connect 历史数据迁移指南

> 配套脚本：`toolchain/migrate.js`（Node.js 22+，使用内置 `node:sqlite`，无需安装任何包）
> 适用机型：Android 17（HealthFitness APEX，HC 数据库 schema v26）实测通过；
> schema 为 AOSP 内部结构，随系统 / APEX 版本变化，**跨版本使用前必须重新核对**
> （自行 `sqlite3 /data/system_ce/0/healthconnect/healthconnect.db ".schema"` 导出
> 实机 DDL 与 `toolchain/migrate.js` 内硬编码的结构/常量逐项比对）。

## 1. ⚠️ 直接修改 hc_db 的风险（必读）

HC 数据库不是普通应用数据文件，**直接写入属于对系统内部结构的侵入式操作**：

1. **系统服务独占管理**：`healthconnect.db` 由 `system_server` 内的
   `HealthConnectServiceImpl` 通过 `SQLiteOpenHelper` 独占打开（journal 模式 +
   内存缓存 + change_log/授权状态缓存）。不先 `stop` framework 就替换文件，
   服务内存中的旧页缓存与磁盘不一致，之后任意一次写入都可能把库写坏。
2. **schema 必须逐版本严格匹配**：内部结构（表/列/生成列/外键）随系统与
   HealthFitness APEX 版本变化（指南编写时已验证为 v26）。用旧版结构的库直接塞进新系统，
   数据库升级逻辑（`DatabaseUpgradeHelper`）可能拒绝打开或破坏性迁移；
   反过来新版库也不一定能被旧系统接受。
3. **内部约束不满足会直接坏库**：`uuid`（16 字节 big-endian BLOB）、外键
   （`app_info_id`/`device_info_id` 指向 application_info_table/device_info_table）、
   `local_date`（本地日 epoch 天数）、`zone_offset`（秒）、记录类型 ID
   （`DataTypeDescriptors` 定义的内部编号）、`dedupe_hash`/`client_record_id`
   语义——任一项填错，轻则 UI 聚合错误 / 记录不可见，重则服务崩溃或查询异常。
4. **SELinux 标签与属主**：库文件必须 `system:system`、`660`、
   `u:object_r:system_data_file:s0`（目录同）。**教训：** 本项目实际发生过的
   一次完整事故即因 `/data/system_ce/0` 与 `healthconnect/` 目录标签被改成
   `app_data_file`，服务用 `CREATE_IF_NECESSARY` 无法建库 → 整个 HC
   "界面异常、授权全丢"。
5. **journal/WAL 残留**：替换时必须删除同目录遗留的 `-journal/-wal/-shm`，
   否则 sqlite 打开时会去回放属于旧库的热日志。
6. **授权（权限）不在本库**：应用对 HC 的读写授权（`android.permission.health.*`）
   由系统运行时权限管理（国行 HyperOS 重启后会被清零，见 HCUnlock 的
   perm_module），改库**不会**授予或恢复任何授权；授权状态以 UI / `pm grant` 为准。
7. **与官方同步通道并存**：HCUnlock / 小米运动健康仍会以 clientRecordId 去重写入，
   直改记录使用 `mi-import-*` 前缀 clientRecordId，同分钟可能出现重复数据
   （无害，可容忍；不要用 `INSERT OR REPLACE` 去覆盖对方数据）。
8. **必须保留回滚点**：任何操作前把设备上的 `healthconnect.db` 备份到
   `/sdcard/hc_pre_import_backup/`（原始数据库），回归方法见第 7 节。
9. **后果自担**：直改库绕过了所有官方校验路径（限流、去重、权限、变更日志、
   备份变更令牌）；系统的"备份和恢复"（导出/导入）对直改记录的支持取决于
   版本（`DatabaseMerger` 要求 `version>=26` 且 DDP 标志开启）。

## 2. 为什么不通过"应用内同步"导入历史数据

直接改库是当前唯一可行路径，原因：

- **HC 服务端 API 限流**：实测 HC 服务端写入配额约 **40 次调用/分钟**
  （`HealthConnectRateLimiter`，超限请求在服务端排队；见 HCUnlock 实测记录）。
  常规的全量历史规模达**百万级记录**（心率、热量、步数/距离、血氧等），
  按每次批量 100 条也要**上万次调用**，纯排队执行即数小时起步，任何一次
  失败还要断点续传/重试；
- **单次批量上限与序列类型**：一次 `insertRecords` 的批量条数有限，心率这类
  序列数据（71 万样本）更受"每次一条主记录"约束，开销非线性放大；
- **全量读取太慢**：应用侧读取只能按时间窗分页查询 + 聚合接口，百万级历史
  需要数千次分页读（每次调用同样受频率限制），在应用生命周期内根本跑不完；
- **无官方批量导入 API**：HC 唯一"全量导入"入口是"备份和恢复"的导出/导入
  流程（面向增量备份文件，格式与版本严格绑定），不提供任意历史灌入接口；
- **小米侧不会重推**：`com.mi.health` 的同步账本将历史标记为已同步，只推增量；
  即使通过 HCUnlock 解锁区域门控让同步放行，也只是新数据增量回填。
  **结论：历史数据只有一个可行入口——直接改库，或等 HC 官方备份恢复。**
- DB 直改：单事务一次成型（秒级完成）、不受限流、结果确定、可校验
  （integrity_check / foreign_key_check / UI 抽查）。

### 2.1 已知问题：小米同步器的 hr 构建 bug（实测 + 根因确认）

小米运动健康 3.58.0 的 `hr` 同步器会**确定性抛出**
`Time instant values must be within session interval`，导致
`sync daily record result:false`，整轮 daily 同步被拖垮（现象即
"HC 授权已开但不再同步"，**仅心率停，步数/睡眠/卡路里正常**）。

**根因（2026-08-26 反编译 + 数据复现确认，两个 Mi 端 bug 叠加）**：

1. **范围映射 bug**（`BaseSyncBiz.syncAggregateAbleRecords`）：30 分钟时间窗列表
   只由 `status=0` 的未同步行生成，但待插实体查询取 `[minRangeStart, maxRangeEnd)`
   的**全窗口（含 status=1 已同步行）**；映射时仅 `time >= 窗end 则跳到下一个窗`，
   不处理**窗与窗间隙**的行。当未同步行不连续（如 00:30-09:29 已标记、09:30 起
   未标记），间隙内的已同步行全部落入 `[09:30:00, 09:59:59]` 窗口 →
   `HeartRateRecord(09:30-09:59, 样本含 08:30-09:29)` → 校验失败 → 批量中止，
   账本永不前进 → 永久卡死。**典型触发场景**：`resting_heart_rate` 行
   （时间戳=当天 08:00）以未同步状态出现，产生前置窗口，而它前后的小时
   数据已同步 → 间隙出现。
2. **`date_time` 载荷格式 bug**：2026-08-23 起手表侧 `resting_heart_rate`
   payload 从 `{"bpm":N,"time":T}` 变为 `{"bpm":N,"date_time":T}`；
   `HrSyncBiz` 解析用的 `HrItem` 只有 `@SerializedName("time")`，
   `date_time` → `getTime()=0` → 样本 1970-01-01 → 必然越界 → 同样异常。
   （8/23 起每天 08:00 的 resting 行都会成为毒样本，直到被修复。）

**判定**：`logcat -d | grep -E "BaseSyncBiz-hr|sync daily record"` 出现
`insert record exception: Time instant values must be within session interval`
且 `sync daily record result:false`；小米库
`…/<UID>/cn/fitness_data` 的 `health_connect_sync_info` 中
`type='hr' AND status=0` 行数持续增长。

**修复方法一（推荐，官方同步收尾）**：把 resting 行 value 中
`"date_time":` 改写为 `"time":`，毒样本即恢复正常；若此前缺失的数据
未在 HC 落库，先按第 5 节把缺失段迁入（官方段格式），再放开同步。
实机已验证：改写后 `sync hr unSync size:3522 → insert record size:N → sync
daily record result:true`，2 天缺失心率全部回填，增量恢复。
一键脚本与完整步骤见 `toolchain/fix_mi_hr_sync.md`。

**修复方法二（数据已迁入 HC 时的应急）**：`health_connect_sync_info` 中
`status != 1` 的行即未同步清单；若已用本工具迁入 HC，可直接标 `status=1`
（拉库 → 本地修改 → 回推，注意 `u0_a312`（uid 10312）属主、`660` 权限与
`app_data_file:s0:c512,c768` SELinux 标签），重启小米运动健康后增量同步恢复
（`sync daily record result:true`）。

## 3. 为什么需要本工具

- 小米运动健康的历史数据（心率 / 步数 / 睡眠 / 血氧 / 运动等）只保存在
  `com.mi.health` 私有库与小米云端，**不会自动全量回填 Health Connect**：
  应用的 HC 同步账本（`health_connect_sync_info`）在历史数据首次同步后即
  标记为"已同步"（行数可达百万级），后续只增量推送新数据。
- HCUnlock（`com.mi.health.hcunlock`）只负责**身体成分**（体重 / 体脂率 / 肌肉量 /
  水份率 / 骨量 / 基础代谢 / 身高）的小米侧权限问题与批量推送，**不负责**心率 /
  步数 / 睡眠等历史数据（且小米运动健康声明的 HC 权限本身不含体重）。
- 因此当 HC 数据库丢失 / 损坏被完整重建后（如误删 `healthconnect.db` 或直接
  修改损坏），历史数据在 HC 侧是空白的，需要本工具一次性迁回。

## 4. 数据来源与前置条件

| 项目 | 说明 |
|---|---|
| 小米源库 | `/data/user/0/com.mi.health/databases/<小米UID>/cn/fitness_data` |
| 小米库伴随文件 | `fitness_data-wal` / `fitness_data-shm`（复制时必须三件套一起拷） |
| HC 目标库 | `/data/system_ce/0/healthconnect/healthconnect.db`（system_server 独占管理） |
| Root | 需要（KernelSU / Magisk），仅用于**复制**和**替换**文件 |
| Node.js | v22.5+（`node:sqlite` 实验特性，默认自带） |

> 小米库位于 `com.mi.health` 私有目录，无法直接 adb pull；
> 需 root `cp` 到 `/data/local/tmp` 或 `/sdcard` 后拉取，含 WAL 保持一致性。
> 复制前先 `am force-stop com.mi.health`，避免复制过程中被写入。

## 5. 使用步骤

### 5.1 准备输入文件

```powershell
# 1) 停掉小米运动健康，复制源库三件套并拉回 PC
adb shell "su -c 'am force-stop com.mi.health && cp /data/user/0/com.mi.health/databases/<UID>/cn/fitness_data* /data/local/tmp/ && chmod 666 /data/local/tmp/fitness_data*'"
adb pull /data/local/tmp/fitness_data            # 与 -wal/-shm 一并拉取

# 2) 拉取设备上最新的 HC 库作为"基底"（保留 HCUnlock 已推送的体重等）
adb shell "su -c 'cp /data/system_ce/0/healthconnect/healthconnect.db /data/local/tmp/hc_live.db && chmod 666 /data/local/tmp/hc_live.db'"
adb pull /data/local/tmp/hc_live.db toolchain/hc_db/healthconnect_live2.db

# 3) 将小米源库放到脚本默认路径（或直接编辑 migrate.js 顶部 SRC 常量）
#    SRC  = toolchain/mi_data/mihealth_bak2/fitness_data
#    BASE = toolchain/hc_db/healthconnect_live2.db
```

### 5.2 运行迁移（全程本地副本操作，不碰设备）

```powershell
node --experimental-sqlite toolchain/migrate.js
```

脚本行为：

- 拷贝 `BASE` 为 `toolchain/hc_db/healthconnect_imported.db`，**不会修改 BASE 本身**；
- 按映射表解析小米源库写入副本（单事务、内存索引去重、幂等可重跑）；
- 结尾自动执行 `PRAGMA integrity_check` 与 `PRAGMA foreign_key_check` 并输出
  计数报告（`toolchain/hc_db/migration_report.json`），**任一校验失败不要回推**。

### 5.3 回推到设备（唯一危险步骤）

```powershell
# 0) 备份设备当前库（回滚保险，务必保留到 /sdcard 或 PC）
adb shell "su -c 'mkdir -p /sdcard/hc_pre_import_backup && cp /data/system_ce/0/healthconnect/healthconnect.db* /sdcard/hc_pre_import_backup/ && chmod 666 /sdcard/hc_pre_import_backup/*'"

# 1) 停 framework（system_server 独占该库，必须让它先关闭连接）
adb shell "su -c 'stop'"

# 2) 清理旧 journal/wal，替换为本地生成的库
adb push toolchain/hc_db/healthconnect_imported.db /data/local/tmp/hc_new.db
adb shell "su -c 'rm -f /data/system_ce/0/healthconnect/healthconnect.db-* \
  && cp /data/local/tmp/hc_new.db /data/system_ce/0/healthconnect/healthconnect.db \
  && chown system:system /data/system_ce/0/healthconnect/healthconnect.db \
  && chmod 660 /data/system_ce/0/healthconnect/healthconnect.db && sync'"

# 3) 重启 framework
adb shell "su -c 'start'"
```

替换后验证：

```powershell
adb shell dumpsys healthconnect        # Database Version : 26 且无异常即服务正常
# UI 验证: HC → 数据和访问权限 → 步数/心率/睡眠 应看到历史分段
```

> 注意：替换后 `healthconnect.db` 的属主 / 权限 / SELinux 标签必须保持
> `system:system`、`660`、`system_data_file`（错标签会使服务无法打开库，
> 表现为"界面异常 / 授权全丢"——本项目实际事故教训，见第 1 节）。

## 6. 数据映射与跳过规则

输出与**小米官方同步格式完全对齐**（以事故前官方库为参照实测），映射与粒度如下：

| 小米源表 (key) | JSON 字段 | HC 目标类型 (record type id) | 粒度 / 注意 |
|---|---|---|---|
| `hr_record` (`heart_rate`/`single_heart_rate`) | `bpm` | HeartRateRecord (11) + 序列表 | **30 分钟段**，段内样本（分钟级） |
| `hr_record` (`resting_heart_rate`) | `bpm` | RestingHeartRateRecord (33) | 每日（瞬时记录） |
| `step_record` (`steps`) | `steps`/`distance`/`calories` | StepsRecord (1) / DistanceRecord (7) / ActiveCaloriesBurnedRecord (2) | **30 分钟聚合段** |
| `calorie_record` (`calories`) | `calories` | ActiveCaloriesBurnedRecord (2) | 30 分钟聚合段 |
| `spo2_record` (`spo2`/`single_spo2`) | `spo2` | OxygenSaturationRecord (22) | **全单点**（不去重） |
| `sleep_segment` (`sleep`) | `items[{start,end,state}]` | SleepSessionRecord (38) + 阶段表 | 每晚（含深/浅/REM 阶段） |
| `sport_report` (`outdoor_walking` 等 10 类) | `start/end/distance/…` | ExerciseSessionRecord (37) | 每次运动 |
| `v02max_record` (`vo2_max`) | `vo2_max` | Vo2MaxRecord (18) | 单点（瞬时记录） |

**官方格式约定**（脚本内硬编码，改前务必核对）：

- **能量单位**：`active_calories_burned_record_table.energy` 的存储单位是 **cal**，
  写入时须 `kcal × 1000`（小米官方写入值 4000.0 = 4 kcal）。这是本工具此前
  数据失真的原因之一；
- **clientRecordId 官方样式**（保证与小米同步器幂等互补，Mi 重推=更新而非重复录入）：
  - hr / steps / distance / calorie：`<UID>-0-<type>-<startSec>-<startSec+1799>`
  - sleep：`<UID>-0-sleep-<wakeBlockStart>-<wakeBlockStart+1799>`（基于 wake 时刻的 30 分钟块）
  - sport：`<UID>-1-sport-<startSec>-<endSec>`
  - spo2：`<UID>-0-spo2-<timeSec>-28800`（28800 = 时区偏移）
- **title / notes**：睡眠与运动记录置 **NULL**（官方写法，不写中文备注）；
- **幂等**：同 `client_record_id` 已存在则跳过，可安全重跑；旧格式
  （`mi-import-*` 前缀）记录会被自动清理后以官方格式重建。

睡眠阶段映射：小米 state `1/2/3/4`（清醒/深/浅/REM）→ HC `1/5/4/6`。

**跳过规则**（脚本内硬编码，报告 `skipped` 节可见）：

- `hlth.gen_*` 手机计步器源（避免与手表重复计步，跳过其全部分钟桶）；
- 体重 / 体脂 / 骨量 / 水分 / 净重 / 基础代谢：**已由 HCUnlock 推送**，且小米运动健康
  声明的 HC 权限不含体重，一律不写；
- 压力 (`stress`)、活力 (`vitality`)、PAI、训练负荷、听力等：HC 无对应记录类型。

## 7. 回滚

```powershell
adb shell "su -c 'stop && cp /sdcard/hc_pre_import_backup/healthconnect.db /data/system_ce/0/healthconnect/healthconnect.db && chown system:system /data/system_ce/0/healthconnect/healthconnect.db && chmod 660 /data/system_ce/0/healthconnect/healthconnect.db && rm -f /data/system_ce/0/healthconnect/healthconnect.db-* && start'"
```

## 8. 产物与参考

| 文件 | 说明 |
|---|---|
| `toolchain/migrate.js` | 迁移脚本（本指南配套，输出官方格式；`toolchain/hc_db/migration_report.json` 为每次运行自动生成，属中间产物可随时删除） |
| `toolchain/hc_db/pre_import_backup/` | 设备回滚备份（PC 侧副本） |
| `/sdcard/hc_pre_import_backup/` | 设备上回滚备份（勿删，直到确认数据无误） |

> 格式参照来源：事故前官方库快照（小米官方 30 分钟聚合 + cal 单位 +
> 官方 clientId 样式均以此为准）；跨版本核对方法见文档引言。

> 本项目（HCUnlock）与健康数据的侵权风险提示：本指南仅用于自有设备、自有
> 账号数据的迁移/恢复；反复强调备份，直改系统数据库前请充分理解第 1 节风险。
