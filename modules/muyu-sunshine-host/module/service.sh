#!/system/bin/sh
# Muyu Sunshine GameStream Host Boot Service (Zero-Copy SM8635 Native HW)
MODDIR="${0%/*}"
LOG="/data/local/tmp/muyu_sunshine.log"
APK="$MODDIR/app/MuyuSunshineHost.apk"
DAEMON_JAR="$MODDIR/daemon/sunshined.jar"
NATIVE_LIB="$MODDIR/lib/libmuyu_sunshine.so"
PKG="com.muyu.sunshine"

TRIES=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$TRIES" -lt 60 ]; do
  sleep 2
  TRIES=$((TRIES + 1))
done
sleep 2

# 1. Install/update Sunshine Host companion app using SHA-256 stamp
STAMP="/data/local/tmp/muyu_sunshine_apk.sha256"
NEW_SHA=$(sha256sum "$APK" 2>/dev/null | cut -d' ' -f1)
OLD_SHA=$(cat "$STAMP" 2>/dev/null)
if [ -f "$APK" ] && ( ! pm path "$PKG" >/dev/null 2>&1 || [ "$NEW_SHA" != "$OLD_SHA" ] ); then
  echo "[$(date '+%Y-%m-%d %H:%M:%S')] Installing/updating $PKG" >> "$LOG"
  if pm install -r -g "$APK" >> "$LOG" 2>&1; then
    echo "$NEW_SHA" > "$STAMP"
  fi
fi

# 2. Stage native JNI engine, device NEON libopus.so (into /data namespace!), & daemon jar
if [ -f "$DAEMON_JAR" ] && [ -f "$NATIVE_LIB" ]; then
  cp -f "$DAEMON_JAR" /data/local/tmp/muyu_sunshined.jar
  cp -f "$NATIVE_LIB" /data/local/tmp/libmuyu_sunshine.so
  if [ -f /apex/com.android.media.swcodec/lib64/libopus.so ]; then
    cp -f /apex/com.android.media.swcodec/lib64/libopus.so /data/local/tmp/libmuyu_opus.so
    chmod 0755 /data/local/tmp/libmuyu_opus.so
  fi
  chmod 0644 /data/local/tmp/muyu_sunshined.jar
  chmod 0755 /data/local/tmp/libmuyu_sunshine.so
  mkdir -p /data/adb/muyu_sunshine

  # Cleanly stop any previous supervisor + daemon before launching fresh instance
  SUP_PID_FILE="/data/local/tmp/muyu_sunshine_sup.pid"
  if [ -f "$SUP_PID_FILE" ]; then
    OLD_SUP=$(cat "$SUP_PID_FILE" 2>/dev/null)
    [ -n "$OLD_SUP" ] && [ "$OLD_SUP" != "$$" ] && kill "$OLD_SUP" 2>/dev/null || true
    rm -f "$SUP_PID_FILE"
  fi
  for p in $(pgrep -f "[m]uyu_sunshine_host/service.sh" 2>/dev/null); do
    [ "$p" != "$$" ] && kill "$p" 2>/dev/null || true
  done
  pkill -f "[M]uyuSunshineHostd" 2>/dev/null || true
  sleep 0.3

  echo "[$(date '+%Y-%m-%d %H:%M:%S')] Starting MuyuSunshineHostd" > "$LOG"
  (
    while true; do
      CLASSPATH=/data/local/tmp/muyu_sunshined.jar /system/bin/app_process /system/bin \
        --nice-name=MuyuSunshineHostd \
        com.muyu.sunshine.daemon.SunshineHostDaemon >> "$LOG" 2>&1
      echo "[$(date '+%Y-%m-%d %H:%M:%S')] MuyuSunshineHostd exited ($?), restarting in 3s..." >> "$LOG"
      sleep 3
    done
  ) </dev/null >/dev/null 2>&1 &
  echo "$!" > "$SUP_PID_FILE"
fi
