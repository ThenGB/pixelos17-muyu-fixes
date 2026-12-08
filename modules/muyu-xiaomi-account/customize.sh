#!/system/bin/sh
ui_print "*********************************************"
ui_print " Muyu Official Xiaomi Account + Settings Tab "
ui_print " com.xiaomi.account R-26.09.28.01 (GL OS4)   "
ui_print " Pure KernelSU + Zygisk (No Vector/LSPosed)  "
ui_print "*********************************************"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
[ -d "$MODPATH/zygisk" ] && set_perm_recursive "$MODPATH/zygisk" 0 0 0755 0644

ui_print "- Ready. Reboot to activate Xiaomi Account & Settings tab."
