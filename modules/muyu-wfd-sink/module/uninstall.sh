#!/system/bin/sh
pkill -f "com.muyu.wfdsink.daemon.WfdSinkDaemon" 2>/dev/null || true
settings put global wifi_display_on 1 2>/dev/null || true
pm uninstall com.muyu.wfdsink 2>/dev/null || true
rm -f /data/local/tmp/muyu_wfd_sinkd.jar /data/local/tmp/muyu_wfd_sinkd.log /data/local/tmp/muyu_wfd_sink_apk.sha256
