// Remove duplicate manual HR segment (keep the official insert with same client_record_id)
const { DatabaseSync } = require('node:sqlite');
const fs = require('fs');

fs.copyFileSync('toolchain/hc_db/dedup_hc.db', 'toolchain/hc_db/dedup_hc_out.db');
const db = new DatabaseSync('toolchain/hc_db/dedup_hc_out.db');
const CID = '1223176628-0-hr-1787535000-1787536799';
const rows = db.prepare("SELECT row_id, last_modified_time, (SELECT COUNT(*) FROM heart_rate_record_series_table s WHERE s.parent_key=heart_rate_record_table.row_id) samples FROM heart_rate_record_table WHERE client_record_id=?").all(CID);
console.log('dup rows:', JSON.stringify(rows));
// remove the OLDEST one (our manual rebuild at 21:50:05), keep the official 22:01:54
if (rows.length > 1) {
  const sorted = [...rows].sort((a, b) => a.last_modified_time - b.last_modified_time);
  const toDel = sorted[0];
  db.exec('BEGIN');
  db.prepare('DELETE FROM heart_rate_record_series_table WHERE parent_key=?').run(toDel.row_id);
  db.prepare('DELETE FROM heart_rate_record_table WHERE row_id=?').run(toDel.row_id);
  db.exec('COMMIT');
  console.log('deleted row_id', toDel.row_id, 'samples', toDel.samples);
} else {
  console.log('no duplicate to remove');
}
console.log('remaining:', JSON.stringify(db.prepare("SELECT row_id, last_modified_time FROM heart_rate_record_table WHERE client_record_id=?").all(CID)));
console.log('integrity:', db.prepare('PRAGMA integrity_check').get().integrity_check, 'fk:', db.prepare('PRAGMA foreign_key_check').all().length);
db.close();
