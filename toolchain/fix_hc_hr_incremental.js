/**
 * HC 库增量修复（配合 Mi hr 同步器 bug 处理）：
 *   1) 重建 8/24 09:30:00-09:59:59 的半成品 HeartRateRecord（含完整 30 分钟样本）——
 *      该段由 Mi 同步器在 09:30:45 以极短样本集写入，后因 Mi bug 从未更新；
 *   2) 补插 8/24 / 8/25 / 8/26 三天的 resting_heart_rate（Mi 账本将标记为已同步，
 *      之后不再由官方推送，需以迁移同款格式手工落库）；
 *   3) activity_date_table 补登记（record_type_id=33）；
 *   4) integrity_check / foreign_key_check 校验。
 *
 * 全程操作本地副本（读 SRC 小米库、读 BASE 设备 HC 库 → 写 OUT），
 * 不动设备；回推流程见工具链其它脚本。格式与 toolchain/migrate.js 完全一致。
 * 运行: node --experimental-sqlite toolchain/fix_hc_hr_incremental.js
 */
const { DatabaseSync } = require('node:sqlite');
const crypto = require('crypto');
const fs = require('fs');

const SRC = 'toolchain/mi_data/fix_mi_fitness_data';         // 小米 fitness_data 副本（只读）
const BASE = 'toolchain/hc_db/fix_hc_live.db';               // 设备最新 HC 库副本
const OUT = 'toolchain/hc_db/fix_hc_out.db';
const TZ = 28800; // UTC+8
const UID = '1223176628';

const RT = { HEART_RATE: 11, RESTING_HR: 33 };
const REC_METHOD_AUTO = 2;
const DEV_MAP = { '889940037': ['Xiaomi', 'Xiaomi Watch S4', 1, 'Xiaomi Watch S4'] };

// 8/24 09:30-09:59:59 的半成品段（与 HC 库中 partial 记录的 client_record_id 一致）
const PARTIAL_SEG = { start: 1787535000, end: 1787536799 };

if (!fs.existsSync(SRC)) throw new Error('src missing: ' + SRC);
if (!fs.existsSync(BASE)) throw new Error('base missing: ' + BASE);
fs.copyFileSync(BASE, OUT);
const mi = new DatabaseSync(SRC, { readOnly: true });
const hc = new DatabaseSync(OUT);
hc.exec('PRAGMA synchronous=OFF; PRAGMA journal_mode=MEMORY; PRAGMA foreign_keys=OFF;');

const report = { started: new Date().toISOString(), hr_segment_rebuilt: false, resting: [], skipped: [], integrity: '', fk: 0 };
const ms = (tSec) => tSec * 1000;
const json = (v) => { try { return JSON.parse(v); } catch { return null; } };
const epochDay = (tSec) => Math.floor((tSec + TZ) / 86400);
const cidEnd = (s) => s + 1799;
const uuid = () => crypto.randomBytes(16);

const APP = hc.prepare("SELECT row_id FROM application_info_table WHERE package_name='com.mi.health'").get();
if (!APP) throw new Error('com.mi.health not registered');
const appId = APP.row_id;

// ---------- 设备行（缺失则插入；sig 固定） ----------
const devGet = hc.prepare('SELECT row_id FROM device_info_table WHERE device_id=?');
const devIns = hc.prepare('INSERT INTO device_info_table (manufacturer, model, device_type, device_id, display_name) VALUES (?,?,?,?,?)');
function devId(sid) {
  const id = 'mihealth.' + sid;
  let row = devGet.get(id);
  if (row) return row.row_id;
  const [man, model, type, disp] = DEV_MAP[sid] || ['Xiaomi', sid, 0, sid];
  return Number(devIns.run(man, model, type, id, disp).lastInsertRowid);
}

// ---------- 1. 重建半成品 HR 段（先删后插，幂等） ----------
const hrRows = mi.prepare(
  "SELECT time, sid, value FROM hr_record WHERE isDeleted=0 AND key IN ('heart_rate','single_heart_rate') AND time>=? AND time<? ORDER BY time"
).all(PARTIAL_SEG.start, PARTIAL_SEG.end + 1);
const samples = [];
for (const r of hrRows) {
  const d = json(r.value);
  if (!d || !(Number.isFinite(d.bpm) && d.bpm > 0)) continue;
  samples.push([r.time, d.bpm]);
}
const cid = `${UID}-0-hr-${PARTIAL_SEG.start}-${cidEnd(PARTIAL_SEG.start)}`;
const old = hc.prepare('SELECT row_id FROM heart_rate_record_table WHERE client_record_id=?').get(cid);
let oldSeries = 0;
if (old) oldSeries = Number(hc.prepare('SELECT COUNT(*) c FROM heart_rate_record_series_table WHERE parent_key=?').get(old.row_id)?.c || 0);
hc.exec('BEGIN');
if (old) {
  hc.prepare('DELETE FROM heart_rate_record_series_table WHERE parent_key=?').run(old.row_id);
  hc.prepare('DELETE FROM heart_rate_record_table WHERE row_id=?').run(old.row_id);
  report.hr_segment_rebuilt = true;
  report.hr_old_samples = oldSeries;
}
const dev = devId(hrRows[0]?.sid || '889940037');
// 官方样式 end = start + 1799s（与 8/24 相邻段一致）
const startMs = ms(PARTIAL_SEG.start), endMs = ms(PARTIAL_SEG.end);
const pid = Number(hc.prepare(
  `INSERT INTO heart_rate_record_table (uuid,last_modified_time,client_record_id,client_record_version,device_info_id,app_info_id,recording_method,dedupe_hash,device_data_provider_id,start_time,start_zone_offset,end_time,end_zone_offset,local_date)
   VALUES (?,?,?,?,?,?,?,NULL,NULL,?,?,?,?,?)`
).run(uuid(), Date.now(), cid, '0', dev, appId, REC_METHOD_AUTO, startMs, TZ, endMs, TZ, epochDay(PARTIAL_SEG.start)).lastInsertRowid);
const seriesIns = hc.prepare('INSERT INTO heart_rate_record_series_table (parent_key, beats_per_minute, epoch_millis) VALUES (?,?,?)');
for (const [t, bpm] of samples) seriesIns.run(pid, bpm, ms(t));
report.hr_samples = samples.length;
hc.exec('COMMIT');
console.log('[1] partial segment rebuilt:', JSON.stringify(report));

// ---------- 2. 补插 resting_heart_rate（8/24-8/26） ----------
const rhrTargets = [1787529600, 1787616000, 1787702400]; // 08:00 CST 每日
hc.exec('BEGIN');
for (const t of rhrTargets) {
  const r = mi.prepare("SELECT time, sid, value FROM hr_record WHERE isDeleted=0 AND key='resting_heart_rate' AND time=?").get(t);
  if (!r) { report.skipped.push({ time: t, why: 'mi row missing' }); continue; }
  const d = json(r.value);
  if (!d || !Number.isFinite(d.bpm)) { report.skipped.push({ time: t, why: 'bpm invalid' }); continue; }
  const tDay = Math.floor(t / 86400) * 86400;
  const cidR = `mi-import-rhr-${Math.floor(t / 3700)}`;
  if (hc.prepare('SELECT row_id FROM resting_heart_rate_record_table WHERE client_record_id=?').get(cidR)) {
    report.skipped.push({ time: t, why: 'already exists' }); continue;
  }
  const rdev = devId(r.sid);
  hc.prepare(
    `INSERT INTO resting_heart_rate_record_table (uuid,last_modified_time,client_record_id,client_record_version,device_info_id,app_info_id,recording_method,dedupe_hash,device_data_provider_id,time,zone_offset,local_date,beats_per_minute)
     VALUES (?,?,?,?,?,?,?,NULL,NULL,?,?,?,?)`
  ).run(uuid(), Date.now(), cidR, '0', rdev, appId, REC_METHOD_AUTO, ms(tDay), TZ, epochDay(tDay), d.bpm);
  report.resting.push({ time: t, bpm: d.bpm, cid: cidR });
}
hc.exec('COMMIT');
console.log('[2] resting inserted:', JSON.stringify(report.resting), 'skipped:', JSON.stringify(report.skipped));

// ---------- 3. activity_date_table 登记（record_type_id=33） ----------
hc.exec('BEGIN');
hc.prepare(`INSERT OR IGNORE INTO activity_date_table (epoch_days, record_type_id) SELECT DISTINCT local_date, ${RT.RESTING_HR} FROM resting_heart_rate_record_table WHERE local_date IS NOT NULL`).run();
hc.exec('COMMIT');

// ---------- 4. 校验 ----------
report.integrity = hc.prepare('PRAGMA integrity_check').get().integrity_check;
report.fk = hc.prepare('PRAGMA foreign_key_check').all().length;
report.seg_row = hc.prepare('SELECT row_id, client_record_id, start_time, end_time, local_date FROM heart_rate_record_table WHERE client_record_id=?').get(cid);
report.seg_series = hc.prepare('SELECT COUNT(*) c, MIN(epoch_millis) mn, MAX(epoch_millis) mx FROM heart_rate_record_series_table WHERE parent_key=?').get(pid);
report.finished = new Date().toISOString();
fs.writeFileSync('toolchain/hc_db/fix_hr_report.json', JSON.stringify(report, null, 2));
console.log('--- report ---');
console.log(JSON.stringify(report, null, 1));
mi.close(); hc.close();
