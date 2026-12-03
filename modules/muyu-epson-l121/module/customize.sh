#!/system/bin/sh
ui_print "============================================================"
ui_print " Native Epson L120 / L121 Printer Driver & Maintenance v1.0.3"
ui_print " Native Android PrintService • USB OTG ESC/P2 • Zero NokoPrint"
ui_print "============================================================"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755

if [ -f "$MODPATH/MuyuEpsonL121.apk" ]; then
  ui_print "- Installing Native Epson L120 / L121 Driver & Utility..."
  cp "$MODPATH/MuyuEpsonL121.apk" /data/local/tmp/MuyuEpsonL121.apk 2>/dev/null || true
  pm install -r -g /data/local/tmp/MuyuEpsonL121.apk >/dev/null 2>&1 \
    || pm install -r -g "$MODPATH/MuyuEpsonL121.apk" >/dev/null 2>&1 || true
  rm -f /data/local/tmp/MuyuEpsonL121.apk
  pm grant com.muyu.epsonl121 android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
fi

# Auto-enable native Android PrintService without overwriting existing print services
SVC="com.muyu.epsonl121/com.muyu.epsonl121.EpsonL121PrintService"
CUR="$(settings get secure enabled_print_services 2>/dev/null)"
case "$CUR" in
  *"$SVC"*) ;;
  ""|"null") settings put secure enabled_print_services "$SVC" >/dev/null 2>&1 || true ;;
  *) settings put secure enabled_print_services "${CUR}:${SVC}" >/dev/null 2>&1 || true ;;
esac

ui_print "- Native PrintService enabled! Connect Epson L120/L121 via USB-C OTG."
