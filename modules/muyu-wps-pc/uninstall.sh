#!/system/bin/sh
pkill -x muyu_mslgd 2>/dev/null || true
pm uninstall com.xiaomi.wpslauncher 2>/dev/null || true
rm -rf /data/vendor/rootfs /data/adb/muyu_wps_pc.log /data/adb/muyu_mslgd_container.log
