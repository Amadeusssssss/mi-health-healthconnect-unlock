#!/system/bin/sh
echo "=== backup HCUnlock data ==="
mkdir -p /data/local/tmp/hcunlock_bak
cp -a /data/user/0/com.mi.health.hcunlock /data/local/tmp/hcunlock_bak/ 2>&1
echo "=== backup lspd config ==="
mkdir -p /data/local/tmp/lspd_bak
cp -a /data/adb/lspd/config/modules_config.db* /data/local/tmp/lspd_bak/ 2>&1
echo "=== state ==="
ls /data/local/tmp/hcunlock_bak/com.mi.health.hcunlock/shared_prefs/ 2>&1
md5sum /data/adb/lspd/config/modules_config.db 2>&1
echo "=== done ==="
