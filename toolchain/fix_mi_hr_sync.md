# 小米运动健康 HR 同步卡死 —— 一键修复（复发仪式）

> 现象：HC 授权正常、别的类型正常，唯独心率不再进 Health Connect；
> logcat 出现 `insert record exception: Time instant values must be within session interval`，
> `sync daily record result:false`。
>
> 适用：小米运动健康 3.58.0 + Xiaomi Watch S4（`com.mi.health`），与本仓库 HCUnlock 环境。

## 根因（必读）

两个**小米侧 bug** 叠加（实测确认，非 HC 问题、非模块问题）：

1. **`BaseSyncBiz.syncAggregateAbleRecords`（v3.58.0）范围映射 bug**：
   时间窗列表只由未同步行生成（30 分钟桶），但待插实体查询取 `[minStart, maxEnd)`
   全窗口（**含已同步行**），且映射时只「前进到下一个窗口」、不处理窗口间隙的行。
   未同步行不连续时（如 00:30-09:29 已标记、09:30 起未标记），间隙内的已同步行
   会被塞进下一个窗口 → 构建出的 `HeartRateRecord` 样本越界 → 异常 → 整轮中止、
   账本永不前进 → 永久卡死。

2. **`date_time` 载荷格式变化**：2026-08-23 起，手表侧 `resting_heart_rate` 的
   payload 从 `{"bpm":49,"time":...}` 变为 `{"bpm":53,"date_time":...}`；
   而 `HrSyncBiz` 解析用的 `HrItem` 只有 `@SerializedName("time")`，
   `date_time` 解析不出 → `getTime()=0` → 样本时间 1970-01-01 → 越界 → 同上异常。
   该行每天 08:00 出现（时间戳=当天 08:00），处于当天同步窗内必被构建成段。

**判定**（任意一条即可确认）：
- `logcat | grep "BaseSyncBiz-hr"` 有上面的异常；
- 小米库 `health_connect_sync_info` 中 `type='hr' AND status=0` 行不断累积；
- 库里 resting 行 value 是 `date_time` 键。

## 修复流程（本仓库已实机验证）

前置：PC 有 `node`（v22+，自带 `node:sqlite`）+ `adb` + root 设备。

```powershell
# 1) 停应用 + 拉最新小米库（三件套）
adb shell "su -c 'am force-stop com.mi.health && sleep 2 && cp /data/data/com.mi.health/databases/1223176628/cn/fitness_data* /data/local/tmp/ && chmod 666 /data/local/tmp/fitness_data*'"
adb pull /data/local/tmp/fitness_data toolchain/mi_data/fix_mi_fitness_data
adb pull /data/local/tmp/fitness_data-wal toolchain/mi_data/fix_mi_fitness_data-wal
adb pull /data/local/tmp/fitness_data-shm toolchain/mi_data/fix_mi_fitness_data-shm

# 2) 修复 resting 行 value（date_time -> time）+ 把已导入 HC 的 resting 行标为已同步
node --experimental-sqlite toolchain/fix_mi_hr_resting.js   # 自动 checkpoint

# 3) 回推（应用已停；主文件替换 + 删旧 wal/shm + 恢复属主/标签）
adb push toolchain/mi_data/fix_mi_fitness_data /data/local/tmp/mi_fixed.db
adb shell "su -c 'M=/data/data/com.mi.health/databases/1223176628/cn && rm -f \$M/fitness_data-wal \$M/fitness_data-shm && cp /data/local/tmp/mi_fixed.db \$M/fitness_data && chown 10312:10312 \$M/fitness_data && chmod 660 \$M/fitness_data && restorecon \$M/fitness_data'"

# 4) 重启应用看结果（应出现 sync hr unSync size:N -> insert record size:x-y 且无异常）
adb shell "logcat -c; monkey -p com.mi.health -c android.intent.category.LAUNCHER 1"
# 期望：`BaseSyncBiz-hr ... insert record size:N - N`、`sync daily record result:true`
```

> 若 HR 数据在 HC 侧早已缺失（比如已中断多天且未迁入），先按
> `toolchain/fix_hc_hr_incremental.js` 的格式把缺失段补进 HC 库
> （停 framework 替换，流程见 `docs/migration-guide.md` 第 5.3 节 + 1 节风险）。
> 本机 2026-08-26 已按此流程修复完毕（含 8/24 09:30 起全部缺失段 + 3 天 resting）。

## 为什么健壮性更优的方案难做

- 修改的是 `com.mi.health` 应用内 Room 库 + 其同步器逻辑（闭源），只能改数据；
- 设备无 sqlite3 二进制，设备端定时守护不可行；PC 端仪式即当前最省事方案；
- 真正根治需小米更新（修 `HrItem` 支持 `date_time` 或修 range 映射），
  遇到版本更新可先 `logcat -d | grep BaseSyncBiz-hr` 确认是否已修复。
