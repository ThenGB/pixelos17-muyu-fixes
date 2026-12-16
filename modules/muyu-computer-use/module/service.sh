#!/system/bin/sh
# Muyu Computer Use Virtual Display + Sidebar Overlay Boot Service
MODDIR="${0%/*}"
LOG="/data/local/tmp/muyu_computer_use.log"
APK="$MODDIR/app/MuyuComputerUse.apk"
DAEMON_JAR="$MODDIR/daemon/computer_used.jar"
PKG="com.muyu.computeruse"

TRIES=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$TRIES" -lt 60 ]; do
  sleep 2
  TRIES=$((TRIES + 1))
done
sleep 2

# 0. Install CLI shortcut into /data/adb/ksu/bin when KernelSU runs without metamodule
if [ -f "$MODDIR/system/bin/muyu-cu" ] && [ -d /data/adb/ksu/bin ]; then
  cp -f "$MODDIR/system/bin/muyu-cu" /data/adb/ksu/bin/muyu-cu
  chmod 0755 /data/adb/ksu/bin/muyu-cu
fi

# 1. Install/update companion overlay APK & grant SYSTEM_ALERT_WINDOW automatically
STAMP="/data/local/tmp/muyu_computer_use_apk.sha256"
NEW_SHA=$(sha256sum "$APK" 2>/dev/null | cut -d' ' -f1)
OLD_SHA=$(cat "$STAMP" 2>/dev/null)
if [ -f "$APK" ] && ( ! pm path "$PKG" >/dev/null 2>&1 || [ "$NEW_SHA" != "$OLD_SHA" ] ); then
  echo "[$(date '+%Y-%m-%d %H:%M:%S')] Installing/updating $PKG" >> "$LOG"
  cp -f "$APK" /data/local/tmp/MuyuComputerUse.apk && chmod 0644 /data/local/tmp/MuyuComputerUse.apk && \
    if pm install -r -g /data/local/tmp/MuyuComputerUse.apk >> "$LOG" 2>&1 \
       || { pm uninstall "$PKG" >/dev/null 2>&1 || true; pm install -g /data/local/tmp/MuyuComputerUse.apk >> "$LOG" 2>&1; }; then
      echo "$NEW_SHA" > "$STAMP"
    fi
  rm -f /data/local/tmp/MuyuComputerUse.apk
fi
appops set "$PKG" SYSTEM_ALERT_WINDOW allow 2>/dev/null || true
appops set "$PKG" POST_NOTIFICATION allow 2>/dev/null || true

# 2. Launch MuyuComputerUseD (idle 0% CPU until 'muyu-cu start')
if [ -f "$DAEMON_JAR" ]; then
  cp -f "$DAEMON_JAR" /data/local/tmp/muyu_computer_used.jar
  chmod 0644 /data/local/tmp/muyu_computer_used.jar

  SUP_PID_FILE="/data/local/tmp/muyu_cu_sup.pid"
  if [ -f "$SUP_PID_FILE" ]; then
    OLD_SUP=$(cat "$SUP_PID_FILE" 2>/dev/null)
    [ -n "$OLD_SUP" ] && [ "$OLD_SUP" != "$$" ] && kill "$OLD_SUP" 2>/dev/null || true
    rm -f "$SUP_PID_FILE"
  fi
  pkill -f "[M]uyuComputerUseD" 2>/dev/null || true
  sleep 0.3

  echo "[$(date '+%Y-%m-%d %H:%M:%S')] Starting MuyuComputerUseD" > "$LOG"
  (
    while true; do
      CLASSPATH=/data/local/tmp/muyu_computer_used.jar /system/bin/app_process /system/bin \
        --nice-name=MuyuComputerUseD \
        com.muyu.computeruse.daemon.MuyuComputerUseDaemon >> "$LOG" 2>&1
      echo "[$(date '+%Y-%m-%d %H:%M:%S')] MuyuComputerUseD exited ($?), restarting in 3s..." >> "$LOG"
      sleep 3
    done
  ) </dev/null >/dev/null 2>&1 &
  echo "$!" > "$SUP_PID_FILE"
fi
