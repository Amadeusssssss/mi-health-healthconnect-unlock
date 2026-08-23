#!/system/bin/sh
# HCUnlock Perm Autogrant - re-grant Health Connect runtime permissions
# for com.mi.health on every boot (fixes auth lost after reboot on HyperOS),
# and for com.mi.health.hcunlock (v1.3.0 body composition sync).
#
# Runs as root in Magisk/KernelSU late_start service context.

LOG=/data/adb/modules/hcunlock_perm/autogrant.log
PACKAGE=com.mi.health
HCPKG=com.mi.health.hcunlock

log() {
  echo "$(date '+%F %T') $*" >> "$LOG"
}

# Wait until Android is fully booted so pm / package manager is ready.
while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 2
done

# Small extra settle time so the package is fully ready for grant ops.
sleep 3

GRANT() {
  if pm grant "$1" "$2" >/dev/null 2>&1; then
    log "granted $2 -> $1"
  else
    log "FAILED $2 -> $1"
  fi
}

# Verify the package is actually installed before touching it.
if [ -n "$(pm list packages "$PACKAGE" 2>/dev/null)" ]; then
  GRANT "$PACKAGE" android.permission.health.WRITE_HEART_RATE
  GRANT "$PACKAGE" android.permission.health.WRITE_SLEEP
  GRANT "$PACKAGE" android.permission.health.WRITE_SPEED
  GRANT "$PACKAGE" android.permission.health.WRITE_STEPS
  GRANT "$PACKAGE" android.permission.health.WRITE_OXYGEN_SATURATION
  GRANT "$PACKAGE" android.permission.health.WRITE_DISTANCE
  GRANT "$PACKAGE" android.permission.health.WRITE_EXERCISE_ROUTE
  GRANT "$PACKAGE" android.permission.health.WRITE_ELEVATION_GAINED
  GRANT "$PACKAGE" android.permission.health.WRITE_ACTIVE_CALORIES_BURNED
  GRANT "$PACKAGE" android.permission.health.WRITE_EXERCISE
  GRANT "$PACKAGE" android.permission.health.READ_EXERCISE_ROUTES
else
  log "ERROR: package $PACKAGE not found; skipping existing grants"
fi

# v1.3.0 body composition sync permissions for HCUnlock companion app.
if [ -n "$(pm list packages "$HCPKG" 2>/dev/null)" ]; then
  GRANT "$HCPKG" android.permission.health.READ_HEIGHT
  GRANT "$HCPKG" android.permission.health.WRITE_HEIGHT
  GRANT "$HCPKG" android.permission.health.READ_WEIGHT
  GRANT "$HCPKG" android.permission.health.WRITE_WEIGHT
  GRANT "$HCPKG" android.permission.health.READ_BODY_FAT
  GRANT "$HCPKG" android.permission.health.WRITE_BODY_FAT
  GRANT "$HCPKG" android.permission.health.READ_LEAN_BODY_MASS
  GRANT "$HCPKG" android.permission.health.WRITE_LEAN_BODY_MASS
  GRANT "$HCPKG" android.permission.health.READ_BODY_WATER_MASS
  GRANT "$HCPKG" android.permission.health.WRITE_BODY_WATER_MASS
  GRANT "$HCPKG" android.permission.health.READ_BONE_MASS
  GRANT "$HCPKG" android.permission.health.WRITE_BONE_MASS
  GRANT "$HCPKG" android.permission.health.READ_BASAL_METABOLIC_RATE
  GRANT "$HCPKG" android.permission.health.WRITE_BASAL_METABOLIC_RATE
else
  log "INFO: package $HCPKG not installed; skip"
fi

log "autogrant done"
exit 0
