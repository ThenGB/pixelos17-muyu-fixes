#!/system/bin/sh
MODDIR=${0%/*}
LOG=/data/adb/muyu_wps_pc.log

echo "$(date '+%F %T') post-fs-data: begin" > "$LOG"

# Set system_file SELinux label for /product/app/MSLgRdp overlay
chcon -R u:object_r:system_file:s0 "$MODDIR/system" 2>/dev/null

# Universal systemless mount: if KernelSU metamodule didn't mount /product/app,
# mount read-only overlayfs before PackageManagerService scans /product/app.
if [ ! -f /product/app/MSLgRdp/MSLgRdp.apk ]; then
    if mount -t overlay overlay -o "lowerdir=$MODDIR/system/product/app:/product/app" /product/app 2>>"$LOG"; then
        echo "$(date '+%F %T') post-fs-data: overlay mounted /product/app (MSLgRdp)" >> "$LOG"
    else
        echo "$(date '+%F %T') post-fs-data: WARN overlay failed for /product/app" >> "$LOG"
    fi
fi

# Prepare IPC/SHM directories early with dedicated mslg_file SELinux label
mkdir -p /dev/shm /dev/msl/rdp /data/vendor/rootfs
chmod 0777 /dev/shm /dev/msl /dev/msl/rdp /data/vendor/rootfs
chcon -R u:object_r:mslg_file:s0 /dev/shm /dev/msl 2>>"$LOG"
chcon u:object_r:mslg_file:s0 /data/vendor/rootfs 2>>"$LOG"
echo "$(date '+%F %T') post-fs-data: done" >> "$LOG"
