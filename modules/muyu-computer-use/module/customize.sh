#!/system/bin/sh
ui_print "Installing Muyu Computer Use Virtual Display (v1.0.0)..."
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/system/bin/muyu-cu" 0 0 0755
ui_print "Installed! Use 'muyu-cu start' after reboot to launch the isolated Computer Use display + sidebar."
