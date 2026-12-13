#!/system/bin/sh
MODDIR=${0%/*}
LOG=/data/adb/muyu_wps_pc.log
ROOTFS=/data/vendor/rootfs
ROOTFS_VER="rootfs-26.04.02.tgz"
KINGSOFT_NAME="wps-office_12.1.2.22554.professional.preload.sw_arm64.deb"
KINGSOFT_MD5="10880bcf67dd2688273f7e8728a3624e"

log() {
    echo "$(date '+%F %T') service: $*" >> "$LOG"
}

(
    # Wait for boot completion & PackageManager
    i=0
    while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 120 ]; do
        sleep 1
        i=$((i + 1))
    done
    i=0
    while ! cmd package list packages >/dev/null 2>&1 && [ $i -lt 60 ]; do
        sleep 1
        i=$((i + 1))
    done
    sleep 2

    log "boot ready; checking MSLgRdp & WpsLauncher"

    # 1. Verify MSLgRdp is present
    if ! pm path com.xiaomi.mslgrdp >/dev/null 2>&1; then
        log "WARN: com.xiaomi.mslgrdp not found in /product/app!"
    fi

    # 2. Install WpsLauncher.apk if missing or older than 505
    CUR_VC=$(dumpsys package com.xiaomi.wpslauncher 2>/dev/null | grep -m1 'versionCode=' | sed 's/.*versionCode=\([0-9]*\).*/\1/')
    [ -z "$CUR_VC" ] && CUR_VC=0
    if [ "$CUR_VC" -lt 505 ] && [ -f "$MODDIR/files/WpsLauncher.apk" ]; then
        log "installing WpsLauncher.apk (current vc=$CUR_VC)..."
        OUT=$(pm install -r -g "$MODDIR/files/WpsLauncher.apk" 2>&1)
        log "pm install WpsLauncher -> $OUT"
    fi

    # 3. Grant required permissions to both apps cleanly
    for pkg in com.xiaomi.mslgrdp com.xiaomi.wpslauncher; do
        appops set "$pkg" MANAGE_EXTERNAL_STORAGE allow 2>/dev/null || true
        appops set "$pkg" SYSTEM_ALERT_WINDOW allow 2>/dev/null || true
        pm grant "$pkg" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
        pm grant "$pkg" android.permission.READ_MEDIA_IMAGES 2>/dev/null || true
        pm grant "$pkg" android.permission.READ_MEDIA_VIDEO 2>/dev/null || true
        pm grant "$pkg" android.permission.READ_MEDIA_AUDIO 2>/dev/null || true
    done

    # 3b. Enable Android 17 native multi-window (Split-Screen + Desktop Windowing + Portrait)
    # for WPS Office PC without modifying/re-signing WpsLauncher.apk
    am compat enable FORCE_RESIZE_APP com.xiaomi.wpslauncher 2>/dev/null || true
    am compat enable OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION com.xiaomi.wpslauncher 2>/dev/null || true
    am compat enable OVERRIDE_ANY_ORIENTATION_TO_USER com.xiaomi.wpslauncher 2>/dev/null || true
    rm -f /dev/msl/rdp/.mw_size 2>/dev/null || true
    log "enabled Android 17 multi-window compat overrides for com.xiaomi.wpslauncher"

    # 4. Extract rootfs-26.04.02.tgz one-time into /data/vendor/rootfs
    mkdir -p "$ROOTFS" "$ROOTFS/tablet" "$ROOTFS/Android" "$ROOTFS/docker_storage" \
             "$ROOTFS/opt/kingsoft" "$ROOTFS/opt/apps" "$ROOTFS/opt/zwcad2025" \
             "$ROOTFS/tmp/msl/rdp" "$ROOTFS/usr"
    chmod 0777 "$ROOTFS" "$ROOTFS/tmp" "$ROOTFS/tmp/msl" "$ROOTFS/tmp/msl/rdp" 2>/dev/null || true

    CUR_RF_VER=$(cat "$ROOTFS/version.txt" 2>/dev/null)
    if [ "$CUR_RF_VER" != "$ROOTFS_VER" ] || [ ! -f "$ROOTFS/.MSLgRdpVersion" ]; then
        log "extracting $ROOTFS_VER into $ROOTFS..."
        if [ -e "$ROOTFS/home/xiaomi/.config/Kingsoft/Office.conf" ]; then
            cp -f "$ROOTFS/home/xiaomi/.config/Kingsoft/Office.conf" "$ROOTFS/Office.conf.bak"
        fi
        if ! tar -xzf "$MODDIR/files/$ROOTFS_VER" -C "$ROOTFS" 2>>"$LOG"; then
            log "ERROR: rootfs extraction failed; leaving version marker unchanged"
            exit 1
        fi
        if [ -e "$ROOTFS/Office.conf.bak" ]; then
            mkdir -p "$ROOTFS/home/xiaomi/.config/Kingsoft"
            mv -f "$ROOTFS/Office.conf.bak" "$ROOTFS/home/xiaomi/.config/Kingsoft/Office.conf"
        fi
        echo -n "$ROOTFS_VER" > "$ROOTFS/version.txt"
        log "rootfs extracted OK"
    fi

    # 5. Pre-extract assets/wps/mslgkingsoftimg from WpsLauncher.apk one-time
    CUR_KS_MD5=$(cat "$ROOTFS/kingsoft_md5.txt" 2>/dev/null | tr -d '\r\n')
    CUR_KS_NAME=$(cat "$ROOTFS/kingsoft.txt" 2>/dev/null | tr -d '\r\n')
    if [ "$CUR_KS_MD5" != "$KINGSOFT_MD5" ] || [ "$CUR_KS_NAME" != "$KINGSOFT_NAME" ] || [ ! -f "$ROOTFS/mslgkingsoftimg" ]; then
        log "extracting assets/wps/mslgkingsoftimg from WpsLauncher.apk..."
        rm -f "$ROOTFS/mslgkingsoftimg.part"
        if unzip -p "$MODDIR/files/WpsLauncher.apk" assets/wps/mslgkingsoftimg > "$ROOTFS/mslgkingsoftimg.part" 2>>"$LOG"; then
            mv -f "$ROOTFS/mslgkingsoftimg.part" "$ROOTFS/mslgkingsoftimg"
            printf '%s\n' "$KINGSOFT_NAME" > "$ROOTFS/kingsoft.txt"
            printf '%s\n' "$KINGSOFT_MD5" > "$ROOTFS/kingsoft_md5.txt"
            chmod 0644 "$ROOTFS/mslgkingsoftimg" "$ROOTFS/kingsoft.txt" "$ROOTFS/kingsoft_md5.txt"
            log "mslgkingsoftimg extracted OK ($(stat -c %s "$ROOTFS/mslgkingsoftimg") bytes)"
        else
            log "ERROR: failed to extract mslgkingsoftimg!"
            rm -f "$ROOTFS/mslgkingsoftimg.part"
        fi
    fi

    # 6. Configure Linux container user product_hyperengine (stock UID 7100 + Android media_rw/inet groups)
    MSLG_UID=7100
    log "configuring container product_hyperengine UID=$MSLG_UID (gid=1023 media_rw + 3003 inet + 9997 everybody)"

    if [ -f "$ROOTFS/etc/passwd" ]; then
        sed -i "s/^product_hyperengine:x:[^:]*:[^:]*:/product_hyperengine:x:${MSLG_UID}:1023:/" "$ROOTFS/etc/passwd"
    fi
    if [ -f "$ROOTFS/etc/group" ]; then
        if grep -q '^product_hyperengine:' "$ROOTFS/etc/group"; then
            sed -i "s/^product_hyperengine:x:[^:]*:/product_hyperengine:x:${MSLG_UID}:/" "$ROOTFS/etc/group"
        else
            echo "product_hyperengine:x:${MSLG_UID}:" >> "$ROOTFS/etc/group"
        fi
        grep -q '^aid_inet:' "$ROOTFS/etc/group" || echo "aid_inet:x:3003:product_hyperengine,root" >> "$ROOTFS/etc/group"
        grep -q '^aid_media_rw:' "$ROOTFS/etc/group" || echo "aid_media_rw:x:1023:product_hyperengine,root" >> "$ROOTFS/etc/group"
        grep -q '^aid_everybody:' "$ROOTFS/etc/group" || echo "aid_everybody:x:9997:product_hyperengine,root" >> "$ROOTFS/etc/group"
    fi
    echo "127.0.0.1 localhost localhost.wbridge.wps.cn" > "$ROOTFS/etc/hosts"
    DNS1=$(dumpsys connectivity 2>/dev/null | grep "VALIDATED" | sed -n 's/.*DnsAddresses: \[\([^]]*\)\].*/\1/p' | tr ', ' '\n' | sed 's|^/||' | grep -E '^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$' | grep -v '^127\.' | head -n 1)
    [ -z "$DNS1" ] && DNS1=$(getprop net.dns1)
    {
        echo "options timeout:2 attempts:2"
        if [ -n "$DNS1" ]; then
            echo "nameserver $DNS1"
        else
            echo "nameserver 8.8.8.8"
            echo "nameserver 1.1.1.1"
        fi
    } > "$ROOTFS/etc/resolv.conf"

    chown -R "${MSLG_UID}:${MSLG_UID}" "$ROOTFS/home/xiaomi" "$ROOTFS/mnt/mslg" /dev/shm 2>/dev/null || true
    chmod 0777 /dev/shm /dev/msl /dev/msl/rdp "$ROOTFS" "$ROOTFS/home/xiaomi" "$ROOTFS/mnt/mslg" "$ROOTFS/mnt/mslg/runtime-dir" "$ROOTFS/mnt/mslg/.X11-unix" 2>/dev/null || true

    # Label files read by WpsLauncher & MSLgRdp with mslg_file SELinux type
    chcon -R u:object_r:mslg_file:s0 /dev/shm /dev/msl 2>/dev/null || true
    chcon u:object_r:mslg_file:s0 "$ROOTFS" "$ROOTFS/version.txt" "$ROOTFS/.MSLgRdpVersion" \
          "$ROOTFS/kingsoft.txt" "$ROOTFS/kingsoft_md5.txt" "$ROOTFS/mslgkingsoftimg" 2>/dev/null || true
    chcon -R u:object_r:mslg_file:s0 "$ROOTFS/home/xiaomi" "$ROOTFS/mnt/mslg" 2>/dev/null || true

    # 7. Mount read-only EROFS images (/usr & /opt/kingsoft) + core bind mounts
    if ! grep -q " $ROOTFS/usr " /proc/mounts; then
        LOOP_USR=$(/system/bin/losetup -r -f --show "$MODDIR/files/mslgusrimg" 2>>"$LOG")
        if [ -n "$LOOP_USR" ] && mount -t erofs -o ro "$LOOP_USR" "$ROOTFS/usr" 2>>"$LOG"; then
            setprop vendor.mslg.mslgusrimg "$LOOP_USR"
            log "mounted $ROOTFS/usr via $LOOP_USR"
        else
            [ -n "$LOOP_USR" ] && /system/bin/losetup -d "$LOOP_USR" 2>/dev/null || true
            log "ERROR: failed to mount $ROOTFS/usr"
        fi
    fi

    if ! grep -q " $ROOTFS/opt/kingsoft " /proc/mounts && [ -f "$ROOTFS/mslgkingsoftimg" ]; then
        LOOP_KS=$(/system/bin/losetup -r -f --show "$ROOTFS/mslgkingsoftimg" 2>>"$LOG")
        if [ -n "$LOOP_KS" ] && mount -t erofs -o ro "$LOOP_KS" "$ROOTFS/opt/kingsoft" 2>>"$LOG"; then
            setprop vendor.mslg.mslgkingsoftimg "$LOOP_KS"
            log "mounted $ROOTFS/opt/kingsoft via $LOOP_KS"
        else
            [ -n "$LOOP_KS" ] && /system/bin/losetup -d "$LOOP_KS" 2>/dev/null || true
            log "ERROR: failed to mount $ROOTFS/opt/kingsoft"
        fi
    fi

    if ! grep -q " $ROOTFS/dev " /proc/mounts; then
        mount --rbind /dev "$ROOTFS/dev" 2>>"$LOG" && mount --make-rslave "$ROOTFS/dev" 2>>"$LOG"
    fi
    if ! grep -q " $ROOTFS/sys " /proc/mounts; then
        mount --rbind /sys "$ROOTFS/sys" 2>>"$LOG" && mount --make-rslave "$ROOTFS/sys" 2>>"$LOG"
    fi
    if ! grep -q " $ROOTFS/proc " /proc/mounts; then
        mount --rbind /proc "$ROOTFS/proc" 2>>"$LOG" && mount --make-rslave "$ROOTFS/proc" 2>>"$LOG"
    fi
    if ! grep -q " $ROOTFS/tmp/msl/rdp " /proc/mounts; then
        mount --rbind /dev/msl/rdp "$ROOTFS/tmp/msl/rdp" 2>>"$LOG" && mount --make-rslave "$ROOTFS/tmp/msl/rdp" 2>>"$LOG"
    fi

    # Wait briefly for unlocked storage to bind /data/media/0 -> /tablet (native f2fs RW via gid 1023!)
    j=0
    while [ ! -d /data/media/0/Android ] && [ $j -lt 20 ]; do
        sleep 1
        j=$((j + 1))
    done
    if [ -d /data/media/0/Android ] && ! grep -q " $ROOTFS/tablet " /proc/mounts; then
        mount --rbind /data/media/0 "$ROOTFS/tablet" 2>>"$LOG"
        mount --make-rslave "$ROOTFS/tablet" 2>>"$LOG"
        mount --bind "$ROOTFS/Android" "$ROOTFS/tablet/Android" 2>>"$LOG"
        log "mounted /data/media/0 -> $ROOTFS/tablet"
    fi

    # Provide system fonts inside container if user has no custom HyperEngine/fonts
    if ! grep -q " $ROOTFS/home/xiaomi/.fonts " /proc/mounts; then
        mkdir -p "$ROOTFS/home/xiaomi/.fonts"
        if [ -d /data/media/0/HyperEngine/fonts ]; then
            mount --rbind /data/media/0/HyperEngine/fonts "$ROOTFS/home/xiaomi/.fonts" 2>>"$LOG"
            mount --make-rslave "$ROOTFS/home/xiaomi/.fonts" 2>>"$LOG"
        elif [ -d /system/fonts ]; then
            mount --bind /system/fonts "$ROOTFS/home/xiaomi/.fonts" 2>>"$LOG"
            mount --make-rslave "$ROOTFS/home/xiaomi/.fonts" 2>>"$LOG"
            mount -o remount,bind,ro "$ROOTFS/home/xiaomi/.fonts" 2>>"$LOG"
        fi
    fi

    # Publish ready properties
    setprop vendor.mslgrootfs.isready 1
    setprop vendor.setup.mslgrootfs 1
    setprop persist.vendor.unzip.mslgrootfs disable
    setprop sys.mslg.optimg.setup ""
    setprop sys.mslg.mounted 1
    setprop sys.mslg.restart 0
    setprop sys.mslg.isalive false

    # 8. Launch the root control daemon and its unprivileged Xwayland monitor.
    install -m 0644 "$MODDIR/files/desktop_window_state.py" "$ROOTFS/etc/muyu-wps-desktop-window.py"
    if [ -f "$MODDIR/files/libmuyu_wps_hook.so" ]; then
        install -m 0755 "$MODDIR/files/libmuyu_wps_hook.so" "$ROOTFS/etc/libmuyu_wps_hook.so"
        printf '/etc/libmuyu_wps_hook.so\n' > "$ROOTFS/etc/ld.so.preload"
    fi
    pkill -x muyu_mslgd 2>/dev/null || true
    WPS_UID=$(cmd package list packages -U --user 0 com.xiaomi.wpslauncher 2>/dev/null |
        sed -n 's/^package:com\.xiaomi\.wpslauncher uid:\([0-9][0-9]*\)$/\1/p')
    [ -z "$WPS_UID" ] && WPS_UID=$(awk '$1 == "com.xiaomi.wpslauncher" {print $2; exit}' /data/system/packages.list 2>/dev/null)
    RDP_UID=$(cmd package list packages -U --user 0 com.xiaomi.mslgrdp 2>/dev/null |
        sed -n 's/^package:com\.xiaomi\.mslgrdp uid:\([0-9][0-9]*\)$/\1/p')
    [ -z "$RDP_UID" ] && RDP_UID=$(awk '$1 == "com.xiaomi.mslgrdp" {print $2; exit}' /data/system/packages.list 2>/dev/null)
    "$MODDIR/bin/muyu_mslgd" "$MSLG_UID" "$WPS_UID" "$RDP_UID" >>"$LOG" 2>&1 &
    log "muyu_mslgd launched (uid=$MSLG_UID wps_uid=$WPS_UID rdp_uid=$RDP_UID)"
) &
