#!/system/bin/sh
MODDIR="${0%/*}"
LOG="$MODDIR/boot.log"
exec > "$LOG" 2>&1

echo "=== [muyu_keyboard_auth_fix] $(date) ==="

BOOT_WAIT=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$BOOT_WAIT" -lt 120 ]; do
  sleep 1
  BOOT_WAIT=$((BOOT_WAIT + 1))
done

# 1. Stop toucheventcheck if it slipped past init.sm8635.rc trigger
if [ "$(getprop init.svc.toucheventcheck)" = "running" ]; then
  stop toucheventcheck 2>/dev/null || killall toucheventcheck 2>/dev/null || true
  sleep 0.5
  echo "Stopped toucheventcheck -> $(getprop init.svc.toucheventcheck)"
fi

# 2. Ensure sepolicy is also live-patched (redundant safety with sepolicy.rule)
if [ -x /data/adb/ksu/bin/ksud ]; then
  /data/adb/ksu/bin/ksud sepolicy patch "allow xiaomi_kbd_auth hal_midevauth_default binder { call transfer }" 2>/dev/null || true
  /data/adb/ksu/bin/ksud sepolicy patch "allow hal_midevauth_default xiaomi_kbd_auth binder { call transfer }" 2>/dev/null || true
fi

# 3. Wait briefly for midevauthd & restart vendor.keyboard-auth if MiAuth didn't complete yet
sleep 2
if ! logcat -d -s xiaomi-keyboard-auth:I 2>/dev/null | grep -q "MiAuth complete"; then
  echo "MiAuth not yet complete in logcat; restarting vendor.keyboard-auth..."
  stop vendor.keyboard-auth 2>/dev/null || true
  sleep 0.5
  start vendor.keyboard-auth 2>/dev/null || true
  sleep 2
fi

logcat -d -s xiaomi-keyboard-auth:I xiaomi-keyboard-auth:E 2>/dev/null | tail -n 10
echo "Done."
