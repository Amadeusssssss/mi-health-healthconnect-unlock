# HCUnlock v1.3.0 — 身体成分同步 + 文档与迁移工具

## 新增：身体成分同步（体脂秤数据 → Health Connect）

HCUnlock 现在可以把小米体脂秤（如 S400，数据已同步到小米运动健康手机端）测得的
身体成分写入 Health Connect：

- **同步数据**：体重、体脂率、肌肉量、水分率、骨量、基础代谢 → HC 原生类型
  （`WeightRecord` / `BodyFatRecord` / `LeanBodyMassRecord` / `BodyWaterMassRecord` /
  `BoneMassRecord` / `BasalMetabolicRateRecord`）；BMI 与内脏脂肪 HC 无对应类型，
  保留在小米侧；
- **身高规则**：与 HC 中最近一条身高比对（差 ≤ 1cm 不写），无记录或差异大才写
  （`HeightRecord`）；
- **同步时机**：界面「同步身体数据（全量历史）」一键补全；或开启「自动同步」后
  前台每 30 秒检测新记录增量写入；
- **实现**：`BodyCompositionSync` + `MiDbReader`（root 复制 `fitness_data(+wal+shm)`
  三件套后只读查询，表结构自适应）+ `HcBridge`（HC framework API，Android 14+）；
  固定 `clientRecordId`（`mi_hcunlock_<type>_<epochSec>`），HC 侧去重、重复同步幂等；
  实测 HC 服务端约 40 次/分钟配额，按 100 条/次合并插入、限流等待重试、断点续传；
- **权限**：14 项 `android.permission.health.{READ,WRITE}_*` 运行时权限 + 必需的
  `VIEW_PERMISSION_USAGE` / `HEALTH_PERMISSIONS` 声明；`perm_module` 开机自动补授
  （与 com.mi.health 的 11 项合并执行）。

## 界面

- 主界面新增「身体数据同步」卡片：全量/增量同步按钮、自动同步开关、进度条、
  完成/失败提示与跳过原因日志（BMI/内脏脂肪）。

## 仓库文档与工具

- **README 重写**为总览入口；新增
  - `docs/module-guide.md`：三大门控 Hook 工作原理、安装启用、实测验证、构建、已知边界；
  - `docs/migration-guide.md`：HC 数据库丢失重建后的历史数据迁移脚本说明
    （`toolchain/migrate.js`，含直接修改 `healthconnect.db` 的风险、应用内 API
    限流/读取慢的取舍、官方格式映射与回滚方法）；
- **迁移脚本**：输出与小米官方同步格式一致（30 分钟聚合、energy 单位 cal、
  官方 `clientRecordId` 样式），幂等可重跑。

## 已知边界

- 需要 Health Connect 已安装（Android 8.0+，身体成分写入需 Android 14+）；
- 国行 HyperOS 重启后 `android.permission.health.*` 授权会清零（ONE_TIME 标志），
  需配合 `HCUnlock-PermAutogrant.zip`（root 开机自动补授）；
- 历史数据（心率/步数/卡路里/睡眠/运动等）由解锁后的小米运动健康自身增量回填，
  本模块自 v1.3.0 起不再提供历史数据补同步（用仓库迁移脚本处理）。

## 更多

详见 `docs/module-guide.md` 与 `docs/migration-guide.md`。
