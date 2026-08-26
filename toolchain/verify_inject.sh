#!/system/bin/sh
echo "=== zygisk/lsposed module state ==="
ls /data/adb/modules/ 2>&1
echo ""
echo "=== kmsg zygisk ==="
tail -40 /data/adb/lspd/log/kmsg.log 2>/dev/null | grep -iE 'zygisk|inject|error|fail' | tail -10
echo ""
echo "=== restart Mi Health ==="
am force-stop com.mi.health
sleep 2
monkey -p com.mi.health -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
sleep 12
echo "=== new verbose entries (tail 60) ==="
ls -t /data/adb/lspd/log/verbose_*.log | head -1 > /tmp/vlog
VLOG=$(cat /tmp/vlog)
echo "log file: $VLOG"
tail -60 "$VLOG" | grep -aiE 'mi.health|hcunlock|inject|LSPosedFramework' | tail -15
echo "=== done ==="
