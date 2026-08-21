#!/system/bin/sh
# HCUnlock Perm Autogrant - re-grant Health Connect runtime permissions
# for com.mi.health on every boot (fixes auth lost after reboot on HyperOS).
#
# Runs as root in Magisk/KernelSU late_start service context.

LOG=/data/adb/modules/hcunlock_perm/autogrant.log
PACKAGE=com.mi.health

log() {
  echo "$(date '+%F %T') $*" >> "$LOG"
}

# Wait until Android is fully booted so pm / package manager is ready.
while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 2
done

# Small extra settle time so the package is fully ready for grant ops.
sleep 5

# Verify the package is actually installed before touching it.
if [ -z "$(pm list packages "$PACKAGE" 2>/dev/null)" ]; then
  log "ERROR: package $PACKAGE not found; aborting"
  exit 1
fi

GRANT() {
  if pm grant "$PACKAGE" "$1" >/dev/null 2>&1; then
    log "granted $1"
  else
    log "FAILED $1"
  fi
}

GRANT android.permission.health.WRITE_HEART_RATE
GRANT android.permission.health.WRITE_SLEEP
GRANT android.permission.health.WRITE_SPEED
GRANT android.permission.health.WRITE_STEPS
GRANT android.permission.health.WRITE_OXYGEN_SATURATION
GRANT android.permission.health.WRITE_DISTANCE
GRANT android.permission.health.WRITE_EXERCISE_ROUTE
GRANT android.permission.health.WRITE_ELEVATION_GAINED
GRANT android.permission.health.WRITE_ACTIVE_CALORIES_BURNED
GRANT android.permission.health.WRITE_EXERCISE
GRANT android.permission.health.READ_EXERCISE_ROUTES

log "autogrant done"
exit 0
