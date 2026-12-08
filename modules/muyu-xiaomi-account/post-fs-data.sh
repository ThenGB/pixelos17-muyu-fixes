#!/system/bin/sh
MODDIR=${0%/*}
LOG=/data/adb/muyu_xiaomi_account.log

echo "$(date '+%F %T') post-fs-data: begin" > "$LOG"

chcon -R u:object_r:system_file:s0 "$MODDIR/system" 2>/dev/null

# 1. Ensure micloud-sdk.jar is available (standalone or alongside muyu_mi_canvas)
if [ ! -f /system_ext/framework/micloud-sdk.jar ] && [ -d "$MODDIR/system/system_ext/framework" ]; then
    if mount -t overlay overlay -o "lowerdir=$MODDIR/system/system_ext/framework:/system_ext/framework" /system_ext/framework 2>>"$LOG"; then
        echo "$(date '+%F %T') post-fs-data: overlay mounted /system_ext/framework" >> "$LOG"
    else
        echo "$(date '+%F %T') post-fs-data: WARN overlay failed for framework" >> "$LOG"
    fi
fi

# 2. Ensure privapp-permissions-com.xiaomi.account.xml (and micloud-sdk.xml) are visible.
# Overlayfs stacks cleanly even if muyu_mi_canvas already mounted /system_ext/etc/permissions.
if [ ! -f /system_ext/etc/permissions/privapp-permissions-com.xiaomi.account.xml ] && [ -d "$MODDIR/system/system_ext/etc/permissions" ]; then
    if mount -t overlay overlay -o "lowerdir=$MODDIR/system/system_ext/etc/permissions:/system_ext/etc/permissions" /system_ext/etc/permissions 2>>"$LOG"; then
        echo "$(date '+%F %T') post-fs-data: overlay mounted /system_ext/etc/permissions" >> "$LOG"
    else
        echo "$(date '+%F %T') post-fs-data: WARN overlay failed for permissions" >> "$LOG"
    fi
fi

# 3. Mount official Xiaomi Account APK systemlessly into /system_ext/priv-app
if [ ! -d /system_ext/priv-app/MIUIXiaomiAccountGlobal ] && [ -d "$MODDIR/system/system_ext/priv-app" ]; then
    if mount -t overlay overlay -o "lowerdir=$MODDIR/system/system_ext/priv-app:/system_ext/priv-app" /system_ext/priv-app 2>>"$LOG"; then
        echo "$(date '+%F %T') post-fs-data: overlay mounted /system_ext/priv-app" >> "$LOG"
    else
        echo "$(date '+%F %T') post-fs-data: WARN overlay failed for priv-app" >> "$LOG"
    fi
fi
