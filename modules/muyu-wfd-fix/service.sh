#!/system/bin/sh
MODDIR="${0%/*}"
LOG="/data/local/tmp/muyu_wfd_fix.log"

# Wait for boot completion
TRIES=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$TRIES" -lt 60 ]; do
  sleep 2
  TRIES=$((TRIES + 1))
done
sleep 2

{
  echo "[$(date '+%Y-%m-%d %H:%M:%S')] muyu_wfd_fix v1.0.0 boot check"

  # Ensure Wireless Display setting is enabled if unset
  CUR_WFD=$(settings get global wifi_display_on 2>/dev/null)
  if [ -z "$CUR_WFD" ] || [ "$CUR_WFD" = "null" ]; then
    settings put global wifi_display_on 1 2>/dev/null || true
    echo "  enabled global wifi_display_on=1"
  else
    echo "  global wifi_display_on=$CUR_WFD"
  fi

  # Verify wfdservice64 (init marks it oneshot; ensure it is running)
  if ! pidof wfdservice64 >/dev/null 2>&1; then
    echo "  wfdservice64 not running; starting via vendor.wfdservice64=enable"
    setprop vendor.wfdservice64 disable
    sleep 0.3
    setprop vendor.wfdservice64 enable
    sleep 1
  fi

  # Report daemon status and verify patched library is mounted
  for svc in wfdservice64 wifidisplayhalservice wfdvndservice wfdhdcphalservice; do
    PID=$(pidof "$svc" 2>/dev/null || echo "STOPPED")
    echo "  daemon $svc: $PID"
  done

  PATCH_CNT=$(xxd -p /system_ext/lib64/libwfdavenhancements.so 2>/dev/null | tr -d '\n' | grep -o "e30305aae4031faa00013fd6" | wc -l | tr -d ' ')
  ORIG_CNT=$(xxd -p /system_ext/lib64/libwfdavenhancements.so 2>/dev/null | tr -d '\n' | grep -o "e3031faae4031faa00013fd6" | wc -l | tr -d ' ')
  TURBO=$(grep -c "<PerformanceLevelTurboMode>1</PerformanceLevelTurboMode>" /vendor/etc/wfdconfig.xml 2>/dev/null || echo 0)
  echo "  libwfdavenhancements.so: patched_sites=$PATCH_CNT unpatched_sites=$ORIG_CNT"
  echo "  wfdconfig.xml: turbo_mode=$TURBO"
} > "$LOG" 2>&1
