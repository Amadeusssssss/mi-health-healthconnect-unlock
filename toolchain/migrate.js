/**
 * Mi Health → Health Connect 历史数据迁移脚本（官方格式版）
 * 全程仅操作本地文件：
 *   源    : toolchain/mi_data/mihealth_bak2/fitness_data   (小米运动健康数据库, 只读)
 *   基底  : toolchain/hc_db/healthconnect_live2.db        (设备最新 HC 库快照)
 *   输出  : toolchain/hc_db/healthconnect_imported.db
 *
 * 输出与小米官方同步格式完全对齐（参照事故前官方库 hc.db 实测）：
 *   - 聚合粒度 30 分钟段（hr/steps/distance/active_calories）
 *   - ActiveCaloriesBurnedRecord 的 energy 单位 = cal（千卡 × 1000）
 *   - clientRecordId 官方样式：1223176628-0-<type>-<start>-<end>（sport 为 -1-；
 *     sleep 基于 wake 时刻 30min 块；spo2 为 <time>-28800）
 *   - 睡眠/运动 title、notes = NULL；spo2 全单点（不去重）
 *   - 幂等：同 client_record_id 已存在则跳过；重跑安全
 * 跳过：体重/体成分（HCUnlock 推送，且小米健康权限不含体重）、hlth.gen_* 手机计步、
 *       stress/pai/vitality 等 HC 无对应类型。
 * 运行: node --experimental-sqlite toolchain/migrate.js
 */
const { DatabaseSync } = require('node:sqlite');
const crypto = require('crypto');
const fs = require('fs');

const SRC = 'toolchain/mi_data/mihealth_bak2/fitness_data';
const BASE = 'toolchain/hc_db/healthconnect_live2.db';
const OUT = 'toolchain/hc_db/healthconnect_imported.db';
const TZ = 28800; // UTC+8 seconds
const UID = '1223176628'; // 小米账号 UID（同步账本 clientId 前缀，如需改请与 Mi 侧一致）

const RT = { STEPS: 1, ACTIVE_CAL: 2, DISTANCE: 7, VO2MAX: 18, HEART_RATE: 11, RESTING_HR: 33, SPO2: 22, SLEEP: 38, EXERCISE: 37 };
const REC_METHOD_AUTO = 2;
const SLEEP_STATE = { 1: 1, 2: 5, 3: 4, 4: 6 }; // Mi state(清/深/浅/REM) -> HC(awake/deep/light/rem)
const SPORT_MAP = {
  outdoor_walking: 53, outdoor_running: 33, indoor_running: 34, outdoor_riding: 4,
  climbing: 29, pingpong: 50, rope_skipping: 58, motion_sensing_game: 58,
  dumbbell_training: 45, free_training: 58,
};
const IGNORE_SID = [/^hlth\.gen_/]; // 手机计步器（与手表重复计数）
// 官方 record_types_used（含官方原有 4=floors,15=speed + 本次导入 33/18）
const RECORD_TYPES_USED = '1,2,4,7,11,15,22,33,37,38,18';

if (!fs.existsSync(SRC)) throw new Error('source db missing (SRC=' + SRC + ')');
if (!fs.existsSync(BASE)) throw new Error('base db missing (BASE=' + BASE + ')');
fs.copyFileSync(BASE, OUT);
const mi = new DatabaseSync(SRC, { readOnly: true });
const hc = new DatabaseSync(OUT);
hc.exec('PRAGMA synchronous=OFF; PRAGMA journal_mode=MEMORY; PRAGMA foreign_keys=OFF;');

const report = { started: new Date().toISOString(), imported: {}, skipped_dup: {}, deleted_old: {} };
const uuid = () => crypto.randomBytes(16);
const epochDay = (tSec) => Math.floor((tSec + TZ) / 86400);
const ms = (tSec) => tSec * 1000;
const json = (v) => { try { return JSON.parse(v); } catch { return null; } };
const cidEnd = (startSec) => startSec + 1799;
const ignored = (sid) => IGNORE_SID.some((r) => r.test(sid));

const APP = hc.prepare("SELECT row_id FROM application_info_table WHERE package_name='com.mi.health'").get();
if (!APP) throw new Error('com.mi.health not registered in base db');
const appId = APP.row_id;

// ---------- 设备信息（可选美化映射；未命中的 did 回退为 sid 本身，类型未知） ----------
const deviceRows = new Map();
const devGet = hc.prepare('SELECT row_id FROM device_info_table WHERE device_id=?');
const devIns = hc.prepare('INSERT INTO device_info_table (manufacturer, model, device_type, device_id, display_name) VALUES (?,?,?,?,?)');
const DEVICE_MODELS = {
  '605491189': ['Xiaomi', 'Redmi Watch 4', 1, 'Redmi Watch 4'],
  '2071947494': ['Xiaomi', 'Redmi Watch 6', 1, 'Redmi Watch 6'],
  '2073642965': ['Xiaomi', 'Redmi Watch 6', 1, 'Redmi Watch 6'],
  '889940037': ['Xiaomi', 'Xiaomi Watch S4', 1, 'Xiaomi Watch S4'],
  '641539221': ['Xiaomi', 'Mi Band 8', 6, '小米手环8'],
  'huami.240704561301': ['Xiaomi', 'Mi Band 5 NFC', 6, '小米手环5 NFC版'],
  'blt.3.1g09uqb5ckc00': ['Xiaomi', 'S400', 3, '小米体脂秤 S400'],
  'xiaomiwear_app': ['Xiaomi', 'Mi Health', 0, '小米运动健康'],
  'xiaomiwear_app_manually': ['Xiaomi', 'Mi Health Manual', 0, '手动添加'],
};
function deviceIdFor(sid) {
  if (deviceRows.has(sid)) return deviceRows.get(sid);
  const [man, model, type, disp] = DEVICE_MODELS[sid] || ['Xiaomi', sid, 0, sid];
  const devId = 'mihealth.' + sid;
  let row = devGet.get(devId);
  if (!row) row = { row_id: Number(devIns.run(man, model, type, devId, disp).lastInsertRowid) };
  deviceRows.set(sid, row.row_id);
  return row.row_id;
}
function existsIn(table, cid) {
  return hc.prepare(`SELECT row_id FROM ${table} WHERE client_record_id=?`).get(cid) !== undefined;
}

// ---------- 0. 清理旧格式（mi-import-* 前缀）记录：允许旧库上重跑升级 ----------
hc.exec('BEGIN');
hc.prepare("DELETE FROM heart_rate_record_series_table WHERE parent_key IN (SELECT row_id FROM heart_rate_record_table WHERE client_record_id LIKE 'mi-import-hr-%')").run();
hc.prepare("DELETE FROM sleep_stages_table WHERE parent_key IN (SELECT row_id FROM sleep_session_record_table WHERE client_record_id LIKE 'mi-import-sleep-%')").run();
for (const t of ['heart_rate_record_table','steps_record_table','distance_record_table','active_calories_burned_record_table','sleep_session_record_table','exercise_session_record_table','oxygen_saturation_record_table']) {
  report.deleted_old[t] = hc.prepare(`DELETE FROM ${t} WHERE client_record_id LIKE 'mi-import-%'`).run().changes;
}
hc.exec('COMMIT');

// ---------- 准备语句 ----------
function prepCommon(table, extraCols, extraPh) {
  const cols = ['uuid','last_modified_time','client_record_id','client_record_version','device_info_id','app_info_id','recording_method','dedupe_hash','device_data_provider_id', ...extraCols];
  const vals = ['?','?','?','?','?','?','?','NULL','NULL', ...extraPh];
  return hc.prepare(`INSERT INTO ${table} (${cols.join(',')}) VALUES (${vals.join(',')})`);
}
const std = (tMs, clientId, dev) => [uuid(), Date.now(), clientId, '0', dev, appId, REC_METHOD_AUTO];
const stepsIns = prepCommon('steps_record_table', ['start_time','start_zone_offset','end_time','end_zone_offset','local_date','count'], ['?','?','?','?','?','?']);
const distIns = prepCommon('distance_record_table', ['start_time','start_zone_offset','end_time','end_zone_offset','local_date','distance'], ['?','?','?','?','?','?']);
const calIns = prepCommon('active_calories_burned_record_table', ['start_time','start_zone_offset','end_time','end_zone_offset','local_date','energy'], ['?','?','?','?','?','?']);
const hrIns = prepCommon('heart_rate_record_table', ['start_time','start_zone_offset','end_time','end_zone_offset','local_date'], ['?','?','?','?','?']);
const hrSeriesIns = hc.prepare('INSERT INTO heart_rate_record_series_table (parent_key, beats_per_minute, epoch_millis) VALUES (?,?,?)');
const spo2Ins = prepCommon('oxygen_saturation_record_table', ['time','zone_offset','local_date','percentage'], ['?','?','?','?']);
const sleepIns = prepCommon('sleep_session_record_table', ['start_time','start_zone_offset','end_time','end_zone_offset','local_date','notes','title'], ['?','?','?','?','?','?','?']);
const sleepStageIns = hc.prepare('INSERT INTO sleep_stages_table (parent_key, stage_start_time, stage_end_time, stage_type) VALUES (?,?,?,?)');
const sportIns = prepCommon('exercise_session_record_table', ['start_time','start_zone_offset','end_time','end_zone_offset','local_date','notes','exercise_type','title','has_route'], ['?','?','?','?','?','?','?','?','?']);
const rhrIns = prepCommon('resting_heart_rate_record_table', ['time','zone_offset','local_date','beats_per_minute'], ['?','?','?','?']);
const vo2Ins = prepCommon('vo2_max_record_table', ['time','zone_offset','local_date','measurement_method','vo2_milliliters_per_minute_kilogram'], ['?','?','?','?','?']);

// ---------- 1. steps/distance/active_calories（30 分钟聚合；energy 单位 cal） ----------
console.log('[1/8] steps + distance + active_calories ...');
const stepRows = mi.prepare("SELECT time, sid, value FROM step_record WHERE isDeleted=0 AND key='steps' ORDER BY sid, time").all();
const buckets = new Map();
for (const r of stepRows) {
  if (ignored(r.sid)) continue;
  const d = json(r.value); if (!d) continue;
  const block = Math.floor(r.time / 1800) * 1800;
  const k = r.sid + '|' + block;
  if (!buckets.has(k)) buckets.set(k, { sid: r.sid, block, steps: 0, dist: 0, cal: 0 });
  const b = buckets.get(k);
  b.steps += Math.round(Number(d.steps) || 0);
  b.dist += Number(d.distance) || 0;
  b.cal += Number(d.calories) || 0;
}
hc.exec('BEGIN');
for (const b of buckets.values()) {
  if (b.steps <= 0) continue;
  const cid = `${UID}-0-step-${b.block}-${cidEnd(b.block)}`;
  if (existsIn('steps_record_table', cid)) { report.skipped_dup.steps = (report.skipped_dup.steps || 0) + 1; continue; }
  const dev = deviceIdFor(b.sid), start = ms(b.block), end = ms(b.block + 1800);
  stepsIns.run(...std(start, cid, dev), start, TZ, end, TZ, epochDay(b.block), b.steps);
  report.imported.steps = (report.imported.steps || 0) + 1;
  if (b.dist > 0) {
    const cidD = `${UID}-0-distance-${b.block}-${cidEnd(b.block)}`;
    if (!existsIn('distance_record_table', cidD)) {
      distIns.run(...std(start, cidD, dev), start, TZ, end, TZ, epochDay(b.block), b.dist);
      report.imported.distance = (report.imported.distance || 0) + 1;
    }
  }
  if (b.cal > 0) {
    const cidC = `${UID}-0-calorie-${b.block}-${cidEnd(b.block)}`;
    if (!existsIn('active_calories_burned_record_table', cidC)) {
      calIns.run(...std(start, cidC, dev), start, TZ, end, TZ, epochDay(b.block), b.cal * 1000);
      report.imported.active_calories = (report.imported.active_calories || 0) + 1;
    }
  }
}
// calorie_record 独立表（可能含 step 表没有的分钟）
const calRows = mi.prepare("SELECT time, sid, value FROM calorie_record WHERE isDeleted=0 AND key='calories' ORDER BY sid, time").all();
const calBuckets = new Map();
for (const r of calRows) {
  if (ignored(r.sid)) continue;
  const d = json(r.value); if (!d) continue;
  const block = Math.floor(r.time / 1800) * 1800;
  const k = r.sid + '|' + block;
  if (!calBuckets.has(k)) calBuckets.set(k, { sid: r.sid, block, cal: 0 });
  calBuckets.get(k).cal += Number(d.calories) || 0;
}
for (const b of calBuckets.values()) {
  const cid = `${UID}-0-calorie-${b.block}-${cidEnd(b.block)}`;
  if (existsIn('active_calories_burned_record_table', cid)) { report.skipped_dup.active_calories = (report.skipped_dup.active_calories || 0) + 1; continue; }
  const dev = deviceIdFor(b.sid), start = ms(b.block), end = ms(b.block + 1800);
  calIns.run(...std(start, cid, dev), start, TZ, end, TZ, epochDay(b.block), b.cal * 1000);
  report.imported.active_calories = (report.imported.active_calories || 0) + 1;
}
hc.exec('COMMIT');
console.log('  steps:', report.imported.steps, 'distance:', report.imported.distance, 'cal:', report.imported.active_calories);

// ---------- 2. heart rate（30 分钟段 + 样本序列） ----------
console.log('[2/8] heart_rate ...');
const hrRows = mi.prepare("SELECT time, sid, value FROM hr_record WHERE isDeleted=0 AND key IN ('heart_rate','single_heart_rate') ORDER BY sid, time").all();
const hrBuckets = new Map();
for (const r of hrRows) {
  const d = json(r.value); if (!d || !(Number.isFinite(d.bpm) && d.bpm > 0)) continue;
  const block = Math.floor(r.time / 1800) * 1800;
  const k = r.sid + '|' + block;
  if (!hrBuckets.has(k)) hrBuckets.set(k, { sid: r.sid, block, samples: [] });
  hrBuckets.get(k).samples.push([r.time, d.bpm]);
}
hc.exec('BEGIN');
for (const b of hrBuckets.values()) {
  const cid = `${UID}-0-hr-${b.block}-${cidEnd(b.block)}`;
  if (existsIn('heart_rate_record_table', cid)) { report.skipped_dup.hr = (report.skipped_dup.hr || 0) + 1; continue; }
  const dev = deviceIdFor(b.sid), start = ms(b.block), end = ms(b.block + 1800);
  const pid = Number(hrIns.run(...std(start, cid, dev), start, TZ, end, TZ, epochDay(b.block)).lastInsertRowid);
  for (const [t, bpm] of b.samples) hrSeriesIns.run(pid, bpm, ms(t));
  report.imported.hr = (report.imported.hr || 0) + 1;
  report.imported.hr_samples = (report.imported.hr_samples || 0) + b.samples.length;
}
hc.exec('COMMIT');
console.log('  hr:', report.imported.hr, 'samples:', report.imported.hr_samples);

// ---------- 3. spo2（全单点，不去重） ----------
console.log('[3/8] spo2 ...');
const spo2Rows = mi.prepare("SELECT time, sid, value FROM spo2_record WHERE isDeleted=0 AND key IN ('spo2','single_spo2') ORDER BY time").all();
hc.exec('BEGIN');
for (const r of spo2Rows) {
  const d = json(r.value); if (!d || !Number.isFinite(d.spo2)) continue;
  const cid = `${UID}-0-spo2-${r.time}-${TZ}`;
  if (existsIn('oxygen_saturation_record_table', cid)) { report.skipped_dup.spo2 = (report.skipped_dup.spo2 || 0) + 1; continue; }
  spo2Ins.run(...std(ms(r.time), cid, deviceIdFor(r.sid)), ms(r.time), TZ, epochDay(r.time), d.spo2);
  report.imported.spo2 = (report.imported.spo2 || 0) + 1;
}
hc.exec('COMMIT');
console.log('  spo2:', report.imported.spo2);

// ---------- 4. sleep（title/notes = NULL；clientId 基于 wake 30min 块） ----------
console.log('[4/8] sleep ...');
const sleepRows = mi.prepare("SELECT key, time, sid, isComplete, value FROM sleep_segment WHERE isDeleted=0 AND key='sleep' ORDER BY time").all();
hc.exec('BEGIN');
for (const r of sleepRows) {
  const d = json(r.value); if (!d) continue;
  const items = d.items && d.items.length ? d.items : null;
  let start, end;
  if (items) {
    start = Math.floor(Math.min(...items.map(i => i.start_time)));
    end = Math.floor(Math.max(...items.map(i => i.end_time)));
  } else {
    start = Math.floor(Number(d.device_bedtime || d.bedtime || 0));
    end = Math.floor(Number(d.device_wake_up_time || d.wake_up_time || 0));
  }
  if (!(start > 0 && end > start)) continue;
  const wakeBlock = Math.floor(end / 1800) * 1800;
  const cid = `${UID}-0-sleep-${wakeBlock}-${cidEnd(wakeBlock)}`;
  if (existsIn('sleep_session_record_table', cid)) { report.skipped_dup.sleep = (report.skipped_dup.sleep || 0) + 1; continue; }
  const dev = deviceIdFor(r.sid);
  const pid = Number(sleepIns.run(...std(ms(start), cid, dev), ms(start), TZ, ms(end), TZ, epochDay(start), null, null).lastInsertRowid);
  if (items) {
    for (const it of items) {
      const st = SLEEP_STATE[it.state]; if (st === undefined || it.end_time <= it.start_time) continue;
      sleepStageIns.run(pid, ms(Math.floor(it.start_time)), ms(Math.floor(it.end_time)), st);
      report.sleepStages = (report.sleepStages || 0) + 1;
    }
  }
  report.imported.sleep = (report.imported.sleep || 0) + 1;
}
hc.exec('COMMIT');
console.log('  sleep:', report.imported.sleep, 'stages:', report.sleepStages || 0);

// ---------- 5. sport（title/notes = NULL；clientId -1- 样式） ----------
console.log('[5/8] sport ...');
const sportRows = mi.prepare("SELECT key, time, sid, value FROM sport_report WHERE isDeleted=0 ORDER BY time").all();
hc.exec('BEGIN');
for (const r of sportRows) {
  const d = json(r.value); if (!d) continue;
  const type = SPORT_MAP[r.key]; if (type === undefined) continue;
  const start = Math.floor(Number(d.start_time || r.time)), end = Math.floor(Number(d.end_time || d.start_time || r.time));
  if (!(start > 0 && end > start)) continue;
  const cid = `${UID}-1-sport-${start}-${end}`;
  if (existsIn('exercise_session_record_table', cid)) { report.skipped_dup.sport = (report.skipped_dup.sport || 0) + 1; continue; }
  sportIns.run(...std(ms(start), cid, deviceIdFor(r.sid)), ms(start), TZ, ms(end), TZ, epochDay(start), null, type, null, 0);
  report.imported.sport = (report.imported.sport || 0) + 1;
}
hc.exec('COMMIT');
console.log('  sport:', report.imported.sport);

// ---------- 6. resting_heart_rate / vo2max（瞬时记录） ----------
console.log('[6/8] resting + vo2max ...');
const rhrRows = mi.prepare("SELECT time, sid, value FROM hr_record WHERE isDeleted=0 AND key='resting_heart_rate' ORDER BY time").all();
hc.exec('BEGIN');
for (const r of rhrRows) {
  const d = json(r.value); if (!d || !Number.isFinite(d.bpm)) continue;
  const tDay = Math.floor(r.time / 86400) * 86400;
  const cid = `mi-import-rhr-${Math.floor(r.time / 3700)}`;
  if (existsIn('resting_heart_rate_record_table', cid)) continue;
  rhrIns.run(...std(ms(tDay), cid, deviceIdFor(r.sid)), ms(tDay), TZ, epochDay(tDay), d.bpm);
  report.imported.resting = (report.imported.resting || 0) + 1;
}
const vo2Rows = mi.prepare("SELECT time, sid, value FROM v02max_record WHERE isDeleted=0 ORDER BY time").all();
for (const r of vo2Rows) {
  const d = json(r.value); if (!d || !Number.isFinite(d.vo2_max)) continue;
  const cid = `mi-import-vo2-${Math.floor(r.time / 3700)}`;
  if (existsIn('vo2_max_record_table', cid)) continue;
  vo2Ins.run(...std(ms(r.time), cid, deviceIdFor(r.sid)), ms(r.time), TZ, epochDay(r.time), 0, d.vo2_max);
  report.imported.vo2 = (report.imported.vo2 || 0) + 1;
}
hc.exec('COMMIT');
console.log('  resting:', report.imported.resting, 'vo2:', report.imported.vo2);

// ---------- 7. 更新 app record_types_used + 重建 activity_date ----------
console.log('[7/8] finalize ...');
hc.prepare("UPDATE application_info_table SET record_types_used=? WHERE package_name='com.mi.health'").run(RECORD_TYPES_USED);
hc.exec('BEGIN');
hc.prepare('DELETE FROM activity_date_table').run();
const dateTables = [
  ['steps_record_table', RT.STEPS], ['distance_record_table', RT.DISTANCE],
  ['active_calories_burned_record_table', RT.ACTIVE_CAL], ['heart_rate_record_table', RT.HEART_RATE],
  ['resting_heart_rate_record_table', RT.RESTING_HR], ['oxygen_saturation_record_table', RT.SPO2],
  ['sleep_session_record_table', RT.SLEEP], ['exercise_session_record_table', RT.EXERCISE],
  ['vo2_max_record_table', RT.VO2MAX],
  ['weight_record_table', 26], ['body_fat_record_table', 17], ['lean_body_mass_record_table', 27],
  ['body_water_mass_record_table', 34], ['bone_mass_record_table', 32],
  ['basal_metabolic_rate_record_table', 16], ['height_record_table', 24],
];
for (const [t, id] of dateTables) {
  hc.prepare(`INSERT OR IGNORE INTO activity_date_table (epoch_days, record_type_id) SELECT DISTINCT local_date, ${id} FROM ${t} WHERE local_date IS NOT NULL`).run();
}
hc.exec('COMMIT');
report.date_index_rows = hc.prepare('SELECT COUNT(*) c FROM activity_date_table').get().c;

// ---------- 8. 校验 ----------
report.integrity = hc.prepare('PRAGMA integrity_check').get().integrity_check;
report.fk_violations = hc.prepare('PRAGMA foreign_key_check').all().length;
report.final = {};
for (const t of ['steps_record_table','distance_record_table','active_calories_burned_record_table','heart_rate_record_table','heart_rate_record_series_table','oxygen_saturation_record_table','sleep_session_record_table','sleep_stages_table','exercise_session_record_table']) {
  report.final[t] = hc.prepare(`SELECT COUNT(*) c FROM ${t}`).get().c;
}
report.finished = new Date().toISOString();
fs.writeFileSync('toolchain/hc_db/migration_report.json', JSON.stringify(report, null, 2));
console.log('--- report ---');
console.log(JSON.stringify(report, null, 1));
mi.close(); hc.close();
