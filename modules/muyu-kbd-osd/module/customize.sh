#!/system/bin/sh
ui_print "==================================================="
ui_print " Adaptive Keyboard OSD Overlay (Pure Zygisk)"
ui_print " Volume • Brightness • Caps Lock (Material You)"
ui_print "==================================================="
ui_print "- Target: com.android.systemui only (dlclose others)"
ui_print "- Replaces stock Volume & Brightness dialogs on kbd"
ui_print "- Adaptive Monet system colors (Dark & Light mode)"
set_perm_recursive "$MODPATH" 0 0 0755 0644
ui_print "- Done! Reboot to activate."
