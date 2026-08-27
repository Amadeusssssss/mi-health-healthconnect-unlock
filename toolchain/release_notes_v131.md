# HCUnlock v1.3.1 — 修复小米心率同步卡死（date_time 载荷 + 范围映射双 bug）

> 现象：HC 授权正常、步数/睡眠/卡路里照常同步，**唯独心率不再进入 Health Connect**；
> logcat 反复出现
> `insert record exception: Time instant values must be within session interval`、
> `sync daily record result:false`。本版本定位并根治该问题（小米侧确定性 bug）。

## 根因（反编译 + 数据复现确认，非 HC 侧问题、非模块门控问题）

小米运动健康 3.58.0 的 hr 同步器存在两个**确定性 bug**：

1. **载荷格式变化**：2026-08-23 起手表端 `resting_heart_rate` 数据从
   `{"bpm":N,"time":T}` 变为 `{"bpm":N,"date_time":T}`，而 `HrSyncBiz` 解析用的
   `HrItem` 只有 `@SerializedName("time")` → `getTime()=0` → 样本时间 1970-01-01
   → `HeartRateRecord` 校验必然失败；
2. **范围映射 bug**：`BaseSyncBiz.syncAggregateAbleRecords` 的 30 分钟时间窗列表
   只由未同步行生成，但实体查询取全窗口（含已同步行），且映射不处理窗口间隙，
   间隙中的已同步行会落入下一个窗口 → 越界样本 → 同上异常。

任一触发即导致整轮 daily 同步中止、同步账本永不前进 → **心率永久卡死**
（典型的「每天 08:00 后停止同步」）。

## 模块改动（仅作用于 hr 同步路径）

- **`FitnessPersistUtils.fromJson` Hook**：解析 `HrItem` 前将 `"date_time":` 兼容
  改写为 `"time":`，直接消化新载荷格式（对未来该格式的其它数据同样生效）；
- **`HrSyncBiz.generateHealthConnectRecordByTimeRange` Hook**：构建心率记录前
  剔除时间不在 `[start,end]` 的实体，消除范围映射 bug 产生的越界样本；
- 二者均为 before-hook 兜底，不改动应用逻辑、不影响大陆服务器/国行设备行为；
  若小米后续版本修复，Hook 会自动空转（无副作用）。

## 配套工具与文档

- `toolchain/fix_mi_hr_resting.js`：复发一键修复（`date_time→time` 改写 +
  可选账本标记 + WAL checkpoint，可安全重复执行）；
- `toolchain/fix_hc_hr_incremental.js`：HC 库增量修复（半成品段重建、resting
  补插，官方 clientRecordId 格式，配合停 framework 替换流程）；
- `toolchain/fix_hc_dedup.js`：清除手动写入的重复记录段；
- `toolchain/repro_mi_bug.js`：对拉取的小米库复现毒窗口计算（诊断用）；
- `toolchain/fix_mi_hr_sync.md`：症状判定、根因、修复仪式完整指南；
- `docs/migration-guide.md` §2.1 更新为反编译确认的完整根因与两种处理方法。

## 本版实机处置记录（2026-08-26）

- 重建 8/24 09:30-09:59:59 半成品心率段（1 样本 → 30 样本）；
- 补插 8/24-8/26 三日静息心率（`mi-import-rhr-*` 官方格式）；
- 恢复小米侧同步账本并重授 11 项健康权限后，官方同步器自动回填
  **8/24 09:30 → 8/26 全量心率**（约 3500 条、2 天），增量恢复
  （`sync hr unSync size:0`、`sync daily record result:true`）。

## 已知边界

- 与 v1.3.0 安装方式一致（LSPosed 模块 + 可选 `HCUnlock-PermAutogrant.zip`），
  升级无破坏性，不修改任何持久化数据；
- 若小米后续版本更改上述类名/方法，Hook 会记录 failed 日志并自动跳过
  （心率同步回到小米官方行为，可到 `toolchain/fix_mi_hr_sync.md` 应急）。

## 更多

详见 `docs/module-guide.md` 与 `docs/migration-guide.md`。
