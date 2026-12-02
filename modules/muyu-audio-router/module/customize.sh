#!/system/bin/sh
ui_print "===================================================="
ui_print " Windows-Style Audio Device & Mic Router v1.0.0"
ui_print " Default + Per-App Profiles • Format • Mic Test"
ui_print "===================================================="

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755

if [ -f "$MODPATH/MuyuAudioRouter.apk" ]; then
  ui_print "- Installing Audio Router Control Center app..."
  pm install -r -g "$MODPATH/MuyuAudioRouter.apk" >/dev/null 2>&1 \
    || cp "$MODPATH/MuyuAudioRouter.apk" /data/local/tmp/MuyuAudioRouter.apk && pm install -r -g /data/local/tmp/MuyuAudioRouter.apk >/dev/null 2>&1
  rm -f /data/local/tmp/MuyuAudioRouter.apk
  pm grant com.muyu.audiorouter android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
  pm grant com.muyu.audiorouter android.permission.BLUETOOTH_CONNECT >/dev/null 2>&1 || true
fi

mkdir -p /data/adb/muyu_audio_router
chmod 0755 /data/adb/muyu_audio_router
ui_print "- Done! Reboot to start privileged Audio Router daemon."
