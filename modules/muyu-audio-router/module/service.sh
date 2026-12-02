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

# Ensure companion app is installed & permissions granted
if ! pm list packages 2>/dev/null | grep -q "^package:com.muyu.audiorouter$"; then
  if [ -f "$MODDIR/MuyuAudioRouter.apk" ]; then
    cp "$MODDIR/MuyuAudioRouter.apk" /data/local/tmp/MuyuAudioRouter.apk
    pm install -r -g /data/local/tmp/MuyuAudioRouter.apk || true
    rm -f /data/local/tmp/MuyuAudioRouter.apk
  fi
fi
pm grant com.muyu.audiorouter android.permission.RECORD_AUDIO 2>/dev/null || true
pm grant com.muyu.audiorouter android.permission.BLUETOOTH_CONNECT 2>/dev/null || true
pm grant com.muyu.audiorouter android.permission.POST_NOTIFICATIONS 2>/dev/null || true

# Launch persistent privileged Audio Router daemon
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

# Start Status Bar Live Sample Rate & Bit-Perfect telemetry service once User 0 unlocks
(
  WAIT_UNLOCK=0
  while [ "$(getprop sys.user.0.ce_available)" != "true" ] && [ ! -d /sdcard/Android ] && [ "$WAIT_UNLOCK" -lt 600 ]; do
    sleep 2
    WAIT_UNLOCK=$((WAIT_UNLOCK + 2))
  done
  sleep 3
  am start-foreground-service -n com.muyu.audiorouter/.AudioTelemetryService >/dev/null 2>&1 || true
) >/dev/null 2>&1 &
