#!/system/bin/sh
MODDIR="${0%/*}"

BOOT_WAIT=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$BOOT_WAIT" -lt 120 ]; do
  sleep 1
  BOOT_WAIT=$((BOOT_WAIT + 1))
done
sleep 2

# Ensure APK is installed and native PrintService remains enabled after every reboot
if ! pm list packages 2>/dev/null | grep -q "^package:com.muyu.epsonl121$"; then
  if [ -f "$MODDIR/MuyuEpsonL121.apk" ]; then
    cp "$MODDIR/MuyuEpsonL121.apk" /data/local/tmp/MuyuEpsonL121.apk
    pm install -r -g /data/local/tmp/MuyuEpsonL121.apk >/dev/null 2>&1 || true
    rm -f /data/local/tmp/MuyuEpsonL121.apk
  fi
fi

# Wait for User 0 unlock before touching secure settings
WAIT_UNLOCK=0
while [ ! -d /sdcard/Android ] && [ "$WAIT_UNLOCK" -lt 600 ]; do
  sleep 2
  WAIT_UNLOCK=$((WAIT_UNLOCK + 2))
done

SVC="com.muyu.epsonl121/com.muyu.epsonl121.EpsonL121PrintService"
CUR="$(settings get secure enabled_print_services 2>/dev/null)"
case "$CUR" in
  *"$SVC"*) ;;
  ""|"null") settings put secure enabled_print_services "$SVC" >/dev/null 2>&1 || true ;;
  *) settings put secure enabled_print_services "${CUR}:${SVC}" >/dev/null 2>&1 || true ;;
esac
