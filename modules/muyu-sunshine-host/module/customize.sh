#!/system/bin/sh
ui_print "============================================================"
ui_print "  Muyu Sunshine GameStream Host v1.0.0 (SM8635 Native HW)"
ui_print "  HEVC/HDR10 144Hz • NEON RS-FEC • Opus 5ms • /dev/uinput"
ui_print "============================================================"
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
[ -f "$MODPATH/lib/libmuyu_sunshine.so" ] && set_perm "$MODPATH/lib/libmuyu_sunshine.so" 0 0 0755
mkdir -p /data/adb/muyu_sunshine
chmod 0755 /data/adb/muyu_sunshine
ui_print "- Staging Sunshine Host daemon, ARM64 NEON native engine & app"
ui_print "- Reboot to activate Sunshine Host & Quick Settings tile!"
