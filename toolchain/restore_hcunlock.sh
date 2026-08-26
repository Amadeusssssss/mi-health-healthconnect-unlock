#!/system/bin/sh
echo "=== restore HCUnlock data ==="
cp -a /data/local/tmp/hcunlock_bak/com.mi.health.hcunlock/. /data/user/0/com.mi.health.hcunlock/ 2>&1
chown -R u0_a439:u0_a439 /data/user/0/com.mi.health.hcunlock 2>&1
echo "=== lspd config check ==="
md5sum /data/adb/lspd/config/modules_config.db 2>&1
echo "=== done ==="
