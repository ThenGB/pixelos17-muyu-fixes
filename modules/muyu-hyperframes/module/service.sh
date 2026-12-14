#!/system/bin/sh
MODDIR=${0%/*}
HF_BASE="/data/adb/hyperframes"
LOG="$HF_BASE/logs/service.log"

mkdir -p "$HF_BASE/logs" "$HF_BASE/tmp" "$HF_BASE/state"

until [ "$(getprop sys.boot_completed)" = "1" ] && [ -d "/sdcard" ]; do
  sleep 3
done

mkdir -p /sdcard/HyperFrames/projects /sdcard/HyperFrames/renders /sdcard/HyperFrames/queue

log() {
  echo "[$(date '+%Y-%m-%d %H:%M:%S')] $*" >> "$LOG"
}

log "Muyu HyperFrames service started (PID $$)"

(
  sleep 25
  while true; do
    [ -f "$HF_BASE/config.env" ] && . "$HF_BASE/config.env"
    if [ "${AUTO_UPDATE:-1}" = "1" ]; then
      if ping -c 1 -W 3 1.1.1.1 >/dev/null 2>&1 || ping -c 1 -W 3 8.8.8.8 >/dev/null 2>&1; then
        log "Checking upstream heygen-com/hyperframes for updates..."
        /system/bin/hyperframes-update --check --apply >> "$HF_BASE/logs/updater.log" 2>&1
      else
        log "Offline; skipping upstream check."
      fi
    fi
    if [ -d "/sdcard/HyperFrames/queue" ]; then
      for proj in /sdcard/HyperFrames/queue/*; do
        [ -d "$proj" ] || continue
        [ -f "$proj/index.html" ] || continue
        pname=$(basename "$proj")
        log "Auto-rendering queued project: $pname"
        /system/bin/hyperframes-render "$proj" "/sdcard/HyperFrames/renders/${pname}.mp4" >> "$HF_BASE/logs/render.log" 2>&1 && \
          mv "$proj" "/sdcard/HyperFrames/projects/${pname}"
      done
    fi
    sleep "${UPDATE_INTERVAL_SEC:-21600}"
  done
) &
