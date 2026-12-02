#!/system/bin/sh
ui_print "==================================================="
ui_print " Bluetooth Codec Indicator & Switcher (Zygisk Only)"
ui_print " No Vector / No LSPosed required!"
ui_print "==================================================="
ui_print "- Target: com.android.settings only (dlclose others)"
ui_print "- Adds live codec badge on Connected devices"
ui_print "- Adds interactive Audio Codec switcher in Details"
set_perm_recursive "$MODPATH" 0 0 0755 0644
ui_print "- Done! Reboot to activate."
