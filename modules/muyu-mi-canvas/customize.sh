#!/system/bin/sh
ui_print "***********************************************"
ui_print "  Muyu Official Xiaomi Mi Canvas v4.1.8"
ui_print "  Systemless KernelSU Port for PixelOS 17"
ui_print "***********************************************"
ui_print "- Source: Official muyu Global OS4.0.2.0.XOYMIXM"
ui_print "- Setting permissions and SELinux contexts..."

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
[ -d "$MODPATH/zygisk" ] && set_perm_recursive "$MODPATH/zygisk" 0 0 0755 0644

ui_print "- Mi Canvas will be installed automatically on next boot"
ui_print "  once the systemless micloud-sdk library is active."
ui_print "- Reboot to finish installation."
