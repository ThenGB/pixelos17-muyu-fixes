#!/system/bin/sh
MODDIR=${0%/*}
LOG=/data/adb/muyu_xiaomi_account.log

(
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

    echo "$(date '+%F %T') service: checking com.xiaomi.account" >> "$LOG"
    PKG_PATH=$(pm path com.xiaomi.account 2>/dev/null)
    echo "$(date '+%F %T') service: pm path -> $PKG_PATH" >> "$LOG"

    if [ -n "$PKG_PATH" ]; then
        # Grant runtime permissions smoothly for seamless login & account sync
        pm grant com.xiaomi.account android.permission.READ_PHONE_STATE 2>/dev/null || true
        pm grant com.xiaomi.account android.permission.POST_NOTIFICATIONS 2>/dev/null || true
        pm grant com.xiaomi.account android.permission.READ_CONTACTS 2>/dev/null || true
        pm grant com.xiaomi.account android.permission.WRITE_CONTACTS 2>/dev/null || true
        pm grant com.xiaomi.account android.permission.BLUETOOTH_CONNECT 2>/dev/null || true
        appops set com.xiaomi.account SYSTEM_ALERT_WINDOW allow 2>/dev/null || true
        # Ensure com.xiaomi.account is never battery-restricted while serving BIND_XIAOMI_ACCOUNT_SERVICE
        dumpsys deviceidle whitelist +com.xiaomi.account >/dev/null 2>&1 || true
        echo "$(date '+%F %T') service: com.xiaomi.account ready" >> "$LOG"
    else
        echo "$(date '+%F %T') service: WARN com.xiaomi.account not registered by PMS!" >> "$LOG"
    fi

    CLOUD_PATH=$(pm path com.miui.cloudservice 2>/dev/null)
    echo "$(date '+%F %T') service: cloudservice pm path -> $CLOUD_PATH" >> "$LOG"
    if [ -n "$CLOUD_PATH" ]; then
        pm grant com.miui.cloudservice android.permission.READ_PHONE_STATE 2>/dev/null || true
        pm grant com.miui.cloudservice android.permission.POST_NOTIFICATIONS 2>/dev/null || true
        dumpsys deviceidle whitelist +com.miui.cloudservice >/dev/null 2>&1 || true
    fi
) &
