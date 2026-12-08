#!/system/bin/sh
# Force Android InputFlinger Native ML Palm Rejector (UnwantedInteractionBlocker) ON
# before system_server reads persist.device_config.input_native_boot.palm_rejection_enabled,
# and guard against flags_health_check wiping persist.device_config.* during boot.
RP="/data/adb/ksu/bin/resetprop"
[ -x "$RP" ] || RP="$(command -v resetprop 2>/dev/null || echo resetprop)"
PROP="persist.device_config.input_native_boot.palm_rejection_enabled"

"$RP" -n "$PROP" true 2>/dev/null || true

(
  i=0
  while [ "$i" -lt 80 ]; do
    "$RP" -n "$PROP" true 2>/dev/null || true
    [ "$(getprop sys.boot_completed)" = "1" ] && [ "$i" -ge 30 ] && break
    sleep 0.25
    i=$((i + 1))
  done
) &
