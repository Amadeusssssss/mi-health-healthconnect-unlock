/**
 * 小米 heart_rate 同步卡死修复：resting_heart_rate 行 value 格式迁移
 *   - 把 health_connect_sync_info 中 resting 行的 value 由
 *     {"bpm":N,"date_time":T} 改写为 {"bpm":N,"time":T}
 *     （Mi HrItem 只认 @SerializedName("time")，date_time -> time=0 -> 样本 1970 -> 越界异常）
 *   - 若 resting 行数据已在 HC 落库（如本仓库 migrate/fix_hc_hr_incremental 已导入），
 *     同时把其 status 置 1（避免其前置窗口再次制造"范围间隙毒样本"）。
 *   - 默认处理路径: toolchain/mi_data/fix_mi_fitness_data（停应用后拉取的三件套合并态）
 *   运行: node --experimental-sqlite toolchain/fix_mi_hr_resting.js [dbPath]
 * 完成后自动 PRAGMA wal_checkpoint(TRUNCATE)，可直接回推主文件。
 */
const { DatabaseSync } = require('node:sqlite');
const path = require('path');

const DB = process.argv[2] || 'toolchain/mi_data/fix_mi_fitness_data';
const db = new DatabaseSync(DB);

const rows = db.prepare("SELECT key, time, value, status FROM health_connect_sync_info WHERE key='resting_heart_rate' AND value LIKE '%date_time%'").all();
console.log('resting rows with date_time:', rows.length);
for (const r of rows) console.log('  ', JSON.stringify(r));

const res = db.prepare(
  "UPDATE health_connect_sync_info SET value=replace(value, '\"date_time\":', '\"time\":') WHERE key='resting_heart_rate' AND value LIKE '%date_time%'"
).run();
console.log('value rewritten:', res.changes);

// 把"已在 HC 落库"的 resting 行标记为已同步（参数: --mark-synced）
if (process.argv.includes('--mark-synced')) {
  const m = db.prepare(
    "UPDATE health_connect_sync_info SET status=1 WHERE key='resting_heart_rate' AND status=0 AND time>=?"
  ).run(process.argv.includes('--all') ? 0 : Date.now() / 1000 - 604800);
  console.log('marked synced:', m.changes);
}

db.prepare('PRAGMA wal_checkpoint(TRUNCATE)').get();
db.close();
console.log('checkpoint done; ready to push-back the main file (delete device -wal/-shm first)');
