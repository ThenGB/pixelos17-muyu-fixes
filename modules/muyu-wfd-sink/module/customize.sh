#!/system/bin/sh
ui_print "================================================="
ui_print "  Muyu Wireless Display Receiver (Sink) v1.0.0"
ui_print "================================================="
ui_print "- Staging WFD Sink UID-1000 P2P daemon (sinkd.jar)"
ui_print "- Staging Wireless Display Receiver app (MuyuWfdSink.apk)"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/daemon/sinkd.jar" 0 0 0644
set_perm "$MODPATH/app/MuyuWfdSink.apk" 0 0 0644

ui_print "- Reboot to activate Wireless Display Receiver & Quick Settings tile!"
