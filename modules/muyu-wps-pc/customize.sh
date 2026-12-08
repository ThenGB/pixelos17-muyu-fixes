#!/system/bin/sh
ui_print "***********************************************"
ui_print "  Muyu Official Xiaomi WPS Office PC Level"
ui_print "  WPS 12.1.2.22554 Pro + PC Frame v3.0.2"
ui_print "  Pure Zygisk + KernelSU Port for PixelOS 17"
ui_print "***********************************************"
ui_print "- Source: Official muyu Android 17 OS4.0.4.0"
ui_print "- Setting permissions..."

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/bin/muyu_mslgd" 0 0 0755
set_perm "$MODPATH/zygisk/arm64-v8a.so" 0 0 0644

ui_print "- MSLG rootfs & WPS Office PC image will be"
ui_print "  prepared automatically on next boot."
ui_print "- Reboot to activate."
