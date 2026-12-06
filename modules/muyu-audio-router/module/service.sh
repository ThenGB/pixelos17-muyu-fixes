#!/system/bin/sh
MODDIR="${0%/*}"
LOG="$MODDIR/daemon.log"
exec > "$LOG" 2>&1

echo "=== [muyu_audio_router] $(date) ==="

BOOT_WAIT=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$BOOT_WAIT" -lt 120 ]; do
  sleep 1
  BOOT_WAIT=$((BOOT_WAIT + 1))
done
sleep 2

# Ensure companion app is installed & permissions granted asynchronously (waits for PackageManager ready)
(
  PM_WAIT=0
  while [ "$PM_WAIT" -lt 20 ]; do
    pm path android >/dev/null 2>&1 && break
    sleep 1
    PM_WAIT=$((PM_WAIT + 1))
  done
  if ! pm path com.muyu.audiorouter >/dev/null 2>&1; then
    if [ -f "$MODDIR/MuyuAudioRouter.apk" ]; then
      cp "$MODDIR/MuyuAudioRouter.apk" /data/local/tmp/MuyuAudioRouter.apk
      pm install -r -g /data/local/tmp/MuyuAudioRouter.apk >/dev/null 2>&1 || true
      rm -f /data/local/tmp/MuyuAudioRouter.apk
    fi
  fi
  pm grant com.muyu.audiorouter android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
  pm grant com.muyu.audiorouter android.permission.BLUETOOTH_CONNECT >/dev/null 2>&1 || true
  pm grant com.muyu.audiorouter android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
) &

# Launch persistent privileged Audio Router daemon
# (AudioTelemetryService is launched on-demand by MuyuAudioRouterd ONLY while audio is playing — zero idle notification!)
(
  while true; do
    echo "Starting MuyuAudioRouterd..."
    CLASSPATH="$MODDIR/bin/service.dex" /system/bin/app_process / \
      --nice-name=MuyuAudioRouterd \
      com.muyu.audiorouter.daemon.AudioRouterDaemon
    echo "MuyuAudioRouterd exited ($?), restarting in 3s..."
    sleep 3
  done
) >/dev/null 2>&1 &
echo "Launched MuyuAudioRouterd supervisor."
