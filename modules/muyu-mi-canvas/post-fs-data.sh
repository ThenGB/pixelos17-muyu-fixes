#!/system/bin/sh
MODDIR=${0%/*}
LOG=/data/adb/muyu_mi_canvas.log

echo "$(date '+%F %T') post-fs-data: begin" > "$LOG"

# Ensure proper SELinux context on overlay files
chcon -R u:object_r:system_file:s0 "$MODDIR/system" 2>/dev/null

# Universal systemless mount: if KernelSU metamodule didn't mount system_ext,
# mount read-only overlayfs cleanly before PackageManagerService scans /system_ext.
if [ ! -f /system_ext/etc/permissions/micloud-sdk.xml ]; then
    if mount -t overlay overlay -o "lowerdir=$MODDIR/system/system_ext/etc/permissions:/system_ext/etc/permissions" /system_ext/etc/permissions 2>>"$LOG"; then
        echo "$(date '+%F %T') post-fs-data: overlay mounted /system_ext/etc/permissions" >> "$LOG"
    else
        echo "$(date '+%F %T') post-fs-data: WARN overlay failed for permissions" >> "$LOG"
    fi
fi

if [ ! -f /system_ext/framework/micloud-sdk.jar ]; then
    if mount -t overlay overlay -o "lowerdir=$MODDIR/system/system_ext/framework:/system_ext/framework" /system_ext/framework 2>>"$LOG"; then
        echo "$(date '+%F %T') post-fs-data: overlay mounted /system_ext/framework" >> "$LOG"
    else
        echo "$(date '+%F %T') post-fs-data: WARN overlay failed for framework" >> "$LOG"
    fi
fi
