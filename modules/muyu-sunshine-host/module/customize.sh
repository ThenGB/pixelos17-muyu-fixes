#!/system/bin/sh
ui_print "============================================================"
ui_print "  Muyu Sunshine GameStream Host v1.1.0 (SM8635 Cortex-X4 LTO)"
ui_print "  2nd Screen VD • 144Hz HEVC/HDR10 • Zero-Alloc RS-FEC • /dev/uinput"
ui_print "============================================================"
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
[ -f "$MODPATH/lib/libmuyu_sunshine.so" ] && set_perm "$MODPATH/lib/libmuyu_sunshine.so" 0 0 0755
mkdir -p /data/adb/muyu_sunshine
chmod 0755 /data/adb/muyu_sunshine
ui_print "- Staging Sunshine Host daemon, ARM64 NEON native engine & app"
ui_print "- Reboot to activate Sunshine Host & Quick Settings tile!"
