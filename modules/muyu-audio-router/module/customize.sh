#!/system/bin/sh
ui_print "============================================================"
ui_print " Audio Router, Per-App Volume & Low-Latency Sync v2.1.0"
ui_print " Multi-Audio • Live Sample Rate • Game LL • Settings Sound"
ui_print "============================================================"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
[ -f "$MODPATH/zygisk/arm64-v8a.so" ] && set_perm "$MODPATH/zygisk/arm64-v8a.so" 0 0 0755

if [ -f "$MODPATH/MuyuAudioRouter.apk" ]; then
  ui_print "- Installing Audio Router Control Center v2.1.0..."
  cp "$MODPATH/MuyuAudioRouter.apk" /data/local/tmp/MuyuAudioRouter.apk 2>/dev/null || true
  pm install -r -g /data/local/tmp/MuyuAudioRouter.apk >/dev/null 2>&1 \
    || pm install -r -g "$MODPATH/MuyuAudioRouter.apk" >/dev/null 2>&1 || true
  rm -f /data/local/tmp/MuyuAudioRouter.apk
  pm grant com.muyu.audiorouter android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
  pm grant com.muyu.audiorouter android.permission.BLUETOOTH_CONNECT >/dev/null 2>&1 || true
  pm grant com.muyu.audiorouter android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
fi

mkdir -p /data/adb/muyu_audio_router
chmod 0755 /data/adb/muyu_audio_router
ui_print "- Done! Reboot to activate daemon, Low-Latency props & Settings integration."
