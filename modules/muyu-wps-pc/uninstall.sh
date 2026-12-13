#!/system/bin/sh
pkill -x muyu_mslgd 2>/dev/null || true
pm uninstall com.xiaomi.wpslauncher 2>/dev/null || true
# Unmount any active bind/erofs mounts under /data/vendor/rootfs in reverse order
# before removing rootfs so /data/media/0 (/tablet) is never touched.
for mp in $(awk '$2 ~ "^/data/vendor/rootfs" {print $2}' /proc/mounts 2>/dev/null | sort -r); do
    umount -l "$mp" 2>/dev/null || true
done
if ! grep -q " /data/vendor/rootfs" /proc/mounts 2>/dev/null; then
    rm -rf /data/vendor/rootfs
fi
rm -rf /data/adb/muyu_wps_pc.log /data/adb/muyu_mslgd_container.log /dev/.muyu_wps_restore_bounds.*
