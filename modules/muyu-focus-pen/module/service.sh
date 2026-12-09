#!/system/bin/sh
MODDIR="${0%/*}"
LOG="$MODDIR/daemon.log"
exec > "$LOG" 2>&1

echo "=== [muyu_focus_pen] $(date) ==="

BOOT_WAIT=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$BOOT_WAIT" -lt 120 ]; do
  sleep 1
  BOOT_WAIT=$((BOOT_WAIT + 1))
done
sleep 2

# Ensure companion app (Settings UI, Partial Screenshot & QS Tile) is installed with BLE permissions granted
(
  PM_WAIT=0
  while [ "$PM_WAIT" -lt 20 ]; do
    pm path android >/dev/null 2>&1 && break
    sleep 1
    PM_WAIT=$((PM_WAIT + 1))
  done
  if [ -f "$MODDIR/MuyuFocusPen.apk" ]; then
    CUR_VER="$(dumpsys package com.muyu.focuspen 2>/dev/null | grep -m1 versionCode= | sed 's/.*versionCode=\([0-9]*\).*/\1/')"
    if [ "$CUR_VER" != "1120" ]; then
      cp "$MODDIR/MuyuFocusPen.apk" /data/local/tmp/MuyuFocusPen.apk
      pm install -r -g /data/local/tmp/MuyuFocusPen.apk >/dev/null 2>&1 || true
      rm -f /data/local/tmp/MuyuFocusPen.apk
    fi
  fi
  pm grant com.muyu.focuspen android.permission.BLUETOOTH_CONNECT >/dev/null 2>&1 || true
  pm grant com.muyu.focuspen android.permission.BLUETOOTH_SCAN >/dev/null 2>&1 || true
) &

# Enable Android InputFlinger ML Palm Rejection and tune ROM XiaomiPen palm lockout to 220ms
# (Keeping 220ms blocks palm noise during active strokes without locking out immediate 2-finger tap-to-undo!)
device_config put input_native_boot palm_rejection_enabled true >/dev/null 2>&1 || true
PALM_XML="/data/user_de/0/org.lineageos.pen/shared_prefs/palm_rejection.xml"
if [ -d "/data/user_de/0/org.lineageos.pen" ]; then
  if [ ! -f "$PALM_XML" ] || grep -q 'value="1200"' "$PALM_XML" 2>/dev/null; then
    mkdir -p /data/user_de/0/org.lineageos.pen/shared_prefs
    cat > "$PALM_XML" <<'EOF'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="palm_rejection_enabled" value="true" />
    <int name="palm_rejection_timeout_ms" value="220" />
</map>
EOF
    PEN_UID="$(stat -c %u:%g /data/user_de/0/org.lineageos.pen 2>/dev/null || echo '10162:10162')"
    chown -R "$PEN_UID" /data/user_de/0/org.lineageos.pen/shared_prefs 2>/dev/null || true
    chmod 660 "$PALM_XML" 2>/dev/null || true
    restorecon -R /data/user_de/0/org.lineageos.pen/shared_prefs 2>/dev/null || true
    am force-stop org.lineageos.pen >/dev/null 2>&1 || true
  fi
fi

# Stop stock dumb mouse-pointer daemon so our HyperOS Laser/Spotlight/Highlighter/Button daemon owns Focus Pen events
stop vendor.focus-pen-mouse 2>/dev/null || true
killall xiaomi-focus-pen-mouse 2>/dev/null || true

(
  while true; do
    stop vendor.focus-pen-mouse 2>/dev/null || true
    echo "Starting muyu_focus_pen_daemon..."
    "$MODDIR/bin/muyu_focus_pen_daemon"
    echo "muyu_focus_pen_daemon exited ($?), restarting in 3s..."
    sleep 3
  done
) >/dev/null 2>&1 &
echo "Launched muyu_focus_pen_daemon supervisor."
