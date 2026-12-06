#!/system/bin/sh
# Muyu Wireless Display (Miracast Sink) Boot Service
MODDIR="${0%/*}"
LOG="/data/local/tmp/muyu_wfd_sinkd.log"
APK="$MODDIR/app/MuyuWfdSink.apk"
DAEMON_JAR="$MODDIR/daemon/sinkd.jar"
PKG="com.muyu.wfdsink"
TARGET_VER="110"

# Wait for boot completion
TRIES=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$TRIES" -lt 60 ]; do
  sleep 2
  TRIES=$((TRIES + 1))
done
sleep 2

# 1. Ensure Wireless Display Receiver app is installed & up to date (uses APK SHA-256 stamp so rebuilds always update)
STAMP_FILE="/data/local/tmp/muyu_wfd_sink_apk.sha256"
NEW_SHA=$(sha256sum "$APK" 2>/dev/null | cut -d' ' -f1)
OLD_SHA=$(cat "$STAMP_FILE" 2>/dev/null)
if [ -f "$APK" ] && ( ! pm path "$PKG" >/dev/null 2>&1 || [ "$NEW_SHA" != "$OLD_SHA" ] ); then
  echo "[$(date '+%Y-%m-%d %H:%M:%S')] Installing/updating $PKG (sha=${NEW_SHA:-none})" >> "$LOG"
  if pm install -r -g "$APK" >> "$LOG" 2>&1; then
    echo "$NEW_SHA" > "$STAMP_FILE"
  fi
fi
pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true

# 2. Launch UID-1000 WFD Sink P2P Controller Daemon (0% idle CPU, blocks on ServerSocket.accept)
if [ -f "$DAEMON_JAR" ]; then
  chmod 0644 "$DAEMON_JAR"
  # Copy to /data/local/tmp/muyu_wfd_sinkd.jar so uid 1000 can always read it regardless of /data/adb dir perms!
  cp -f "$DAEMON_JAR" /data/local/tmp/muyu_wfd_sinkd.jar
  chmod 0644 /data/local/tmp/muyu_wfd_sinkd.jar
  chown 1000:1000 /data/local/tmp/muyu_wfd_sinkd.jar 2>/dev/null || true

  # Stop any previous instance
  pkill -f "com.muyu.wfdsink.daemon.WfdSinkDaemon" 2>/dev/null || true
  sleep 0.3

  echo "[$(date '+%Y-%m-%d %H:%M:%S')] Starting WfdSinkDaemon (uid=1000)" > "$LOG"
  (
    while true; do
      su 1000 -c "CLASSPATH=/data/local/tmp/muyu_wfd_sinkd.jar app_process /system/bin com.muyu.wfdsink.daemon.WfdSinkDaemon" >> "$LOG" 2>&1
      echo "[$(date '+%Y-%m-%d %H:%M:%S')] WfdSinkDaemon exited ($?), restarting in 3s..." >> "$LOG"
      sleep 3
    done
  ) &
fi
