#!/system/bin/sh
ui_print "==============================================="
ui_print " muyu Keyboard MiAuth SELinux Fix (PixelOS 17)"
ui_print " Target: Xiaomi Pad 7 Pro (muyu) 20261130+"
ui_print "==============================================="
ui_print "- Adds missing SELinux binder rule:"
ui_print "  xiaomi_kbd_auth <-> hal_midevauth_default"
ui_print "- Stops toucheventcheck if running"
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
ui_print "- Done! Reboot to activate."
