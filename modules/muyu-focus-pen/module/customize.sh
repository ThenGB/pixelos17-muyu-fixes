#!/system/bin/sh
ui_print "============================================================"
ui_print " Xiaomi Focus Pen Suite v1.2.1 (HyperOS Experience)"
ui_print " Native ML Palm Rejection • Adaptive 144Hz • Smart Charging"
ui_print "============================================================"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
[ -f "$MODPATH/bin/muyu_focus_pen_daemon" ] && set_perm "$MODPATH/bin/muyu_focus_pen_daemon" 0 0 0755
[ -f "$MODPATH/zygisk/arm64-v8a.so" ] && set_perm "$MODPATH/zygisk/arm64-v8a.so" 0 0 0755

if [ -f "$MODPATH/MuyuFocusPen.apk" ]; then
  ui_print "- Installing Xiaomi Focus Pen Settings & QS Tile..."
  cp "$MODPATH/MuyuFocusPen.apk" /data/local/tmp/MuyuFocusPen.apk 2>/dev/null || true
  pm install -r -g /data/local/tmp/MuyuFocusPen.apk >/dev/null 2>&1 \
    || pm install -r -g "$MODPATH/MuyuFocusPen.apk" >/dev/null 2>&1 || true
  rm -f /data/local/tmp/MuyuFocusPen.apk
fi

mkdir -p /data/adb/muyu_focus_pen
chmod 0755 /data/adb/muyu_focus_pen
ui_print "- Done! Reboot to activate Xiaomi Focus Pen Suite."
