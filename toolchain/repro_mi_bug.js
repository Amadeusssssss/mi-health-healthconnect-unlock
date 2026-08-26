// Replicate BaseSyncBiz.syncAggregateAbleRecords mapping logic against the real DB copy
// and find the first poisoned HeartRateRecord (samples outside [start,end]).
// Usage: node --experimental-sqlite toolchain/repro_mi_bug.js <dbPath>
const { DatabaseSync } = require('node:sqlite');

const DB = process.argv[2];
const db = new DatabaseSync(DB, { readOnly: true });

const NOW = Math.floor(Date.now() / 1000);
const RECORD_MAX_LIFETIME = 604800;
const watermark = NOW - RECORD_MAX_LIFETIME;

// --- 1. syncBiz: unSync list (dataType=0, type='hr') ---
const unSync = db.prepare(
  "SELECT time, key, sid, status, value, timeZoneOffset FROM health_connect_sync_info WHERE dataType=0 AND type='hr' AND status=0 AND time>=? AND time<? ORDER BY time ASC"
).all(watermark, NOW);
console.log('unSync size:', unSync.length);

// --- 2. calcTimeRangeByUnSyncRecords (idempotent per instant; bucket = 30-min of the hour) ---
function calcTimeRange(tSec) {
  const d = new Date(tSec * 1000);
  const minute = d.getUTCMinutes();
  let startMin = 0, endMin = 59;
  if (minute >= 0 && minute <= 29) { startMin = 0; endMin = 29; }
  else { startMin = 30; endMin = 59; }
  const start = d.getTime() - d.getUTCMilliseconds() - minute * 60000 + startMin * 60000;
  const end = start + (endMin - startMin) * 60000 + 59000;
  return [Math.floor(start / 1000), Math.floor(end / 1000)];
}
const rangeMap = new Map(); // insertion-ordered
for (const r of unSync) {
  const [s, e] = calcTimeRange(r.time);
  if (!rangeMap.has(s)) rangeMap.set(s, e);
}
const ranges = [...rangeMap.entries()].map(([s, e]) => ({ start: s, end: e }));
const minStart = Math.min(...ranges.map(r => r.start));
const maxEnd = Math.max(...ranges.map(r => r.end));
console.log('ranges:', ranges.length, 'first:', ranges[0], 'last:', ranges[ranges.length - 1], 'window:', minStart, maxEnd);

// --- 3. getSyncedByTypeAndTimeRange(0, 'hr', minStart, maxEnd) — ALL rows incl status=1 ---
const entities = db.prepare(
  "SELECT time, key, sid, status, value FROM health_connect_sync_info WHERE dataType=0 AND type='hr' AND time>=? AND time<? ORDER BY time ASC"
).all(minStart, maxEnd);
console.log('all entities in window:', entities.length);

// --- 4. mapping loop with the gap bug ---
const map = new Map(); // TimeRange object -> entities
let idx = 0;
for (const e of entities) {
  let cur = ranges[idx];
  if (e.time >= cur.end && idx < ranges.length - 1) { idx++; cur = ranges[idx]; }
  if (!map.has(idx)) map.set(idx, []);
  map.get(idx).push(e);
}
let poisoned = 0;
for (const [i, list] of map) {
  const tr = ranges[i];
  const bad = list.filter(e => e.time < tr.start || e.time > tr.end);
  if (bad.length) {
    poisoned++;
    if (poisoned <= 5) {
      console.log(`POISONED range [${tr.start},${tr.end}] entities=${list.length} bad=${bad.length} e.g.`, bad.slice(0, 3).map(e => `${e.time}(${e.key},st${e.status})${JSON.stringify(e.value)}`).join(' | '));
    }
  }
}
console.log('total poisoned ranges:', poisoned, '/', map.size);
