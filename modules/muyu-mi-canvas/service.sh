#!/system/bin/sh
MODDIR=${0%/*}
LOG=/data/adb/muyu_mi_canvas.log
APK="$MODDIR/files/Creation.apk"
TARGET_VC=418

(
    # Wait for boot completion
    i=0
    while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 120 ]; do
        sleep 1
        i=$((i + 1))
    done

    # Wait for PackageManager service readiness
    i=0
    while ! cmd package list packages >/dev/null 2>&1 && [ $i -lt 60 ]; do
        sleep 1
        i=$((i + 1))
    done
    sleep 2

    echo "$(date '+%F %T') service: checking com.miui.creation" >> "$LOG"
    if [ ! -f /system_ext/framework/micloud-sdk.jar ]; then
        echo "$(date '+%F %T') service: ERROR micloud-sdk.jar not mounted!" >> "$LOG"
        exit 1
    fi

    CUR_VC=$(dumpsys package com.miui.creation 2>/dev/null | grep -m1 'versionCode=' | sed 's/.*versionCode=\([0-9]*\).*/\1/')
    [ -z "$CUR_VC" ] && CUR_VC=0
    echo "$(date '+%F %T') service: current versionCode=$CUR_VC target=$TARGET_VC" >> "$LOG"

    NEED_REINSTALL=0
    if [ "$CUR_VC" -lt "$TARGET_VC" ]; then
        NEED_REINSTALL=1
    elif pm path com.muyu.micloudperms >/dev/null 2>&1 && dumpsys package com.miui.creation 2>/dev/null | grep -q 'CLOUD_MANAGER: granted=false'; then
        NEED_REINSTALL=1
    fi

    if [ "$NEED_REINSTALL" -eq 1 ] && [ -f "$APK" ]; then
        echo "$(date '+%F %T') service: installing/refreshing official Mi Canvas APK..." >> "$LOG"
        OUT=$(pm install -r -g "$APK" 2>&1)
        echo "$(date '+%F %T') service: pm install -> $OUT" >> "$LOG"
    fi

    # Grant smooth overlay/storage permissions without noisy prompts
    appops set com.miui.creation SYSTEM_ALERT_WINDOW allow 2>/dev/null || true
    appops set com.miui.creation MANAGE_EXTERNAL_STORAGE allow 2>/dev/null || true
    pm grant com.miui.creation android.permission.READ_MEDIA_IMAGES 2>/dev/null || true
    pm grant com.miui.creation android.permission.POST_NOTIFICATIONS 2>/dev/null || true
    echo "$(date '+%F %T') service: ready" >> "$LOG"
) &
