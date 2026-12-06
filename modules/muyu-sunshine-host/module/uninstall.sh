#!/system/bin/sh
pkill -f "[M]uyuSunshineHostd" 2>/dev/null || true
rm -f /data/local/tmp/muyu_sunshined.jar /data/local/tmp/libmuyu_sunshine.so /data/local/tmp/muyu_sunshine.log /data/local/tmp/muyu_sunshine_apk.sha256
pm uninstall com.muyu.sunshine >/dev/null 2>&1 || true
