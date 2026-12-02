#!/system/bin/sh
# Runs after boot completes:
#  1. Clears bootloop guard once sys.boot_completed=1
#  2. Commits persist.sys.pihooks.disable.* via property_service (setprop) so they persist in /data/property/persistent_properties
#  3. Re-verifies Verified Boot props & Tricky Store Leaf Hack target.txt (Android 17 osVersion=170000 safe)

MODDIR="${0%/*}"
LOG="$MODDIR/runtime/boot.log"
mkdir -p "$MODDIR/runtime"
exec >> "$LOG" 2>&1

echo "=== [service] $(date) ==="

BOOT_WAIT=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$BOOT_WAIT" -lt 120 ]; do
  sleep 1
  BOOT_WAIT=$((BOOT_WAIT + 1))
done

if [ "$(getprop sys.boot_completed)" = "1" ]; then
  rm -f "$MODDIR/.boot_count"
  echo "Boot completed cleanly; cleared bootloop guard."
fi

if command -v resetprop >/dev/null 2>&1; then
  RP="resetprop"
elif [ -x /data/adb/ksu/bin/resetprop ]; then
  RP="/data/adb/ksu/bin/resetprop"
elif [ -x /data/adb/magisk/resetprop ]; then
  RP="/data/adb/magisk/resetprop"
else
  RP=""
fi

# Commit PixelOS PropImitationHooks disable flags via setprop so init persists them to /data/property/persistent_properties
setprop persist.sys.pihooks.disable.gms_props true
setprop persist.sys.pihooks.disable.gms_key_attestation_block true

# Re-verify late Verified Boot properties (in case vendor init modified any after post-fs-data)
if [ -n "$RP" ]; then
  if [ -s /data/adb/boot_hash ]; then
    HASH_VAL="$(grep -v '^#' /data/adb/boot_hash | tr -d '[:space:]' | tr '[:upper:]' '[:lower:]')"
    if [ "${#HASH_VAL}" -eq 64 ] && [ "$($RP ro.boot.vbmeta.digest 2>/dev/null)" != "$HASH_VAL" ]; then
      $RP -n ro.boot.vbmeta.digest "$HASH_VAL"
    fi
  fi
  [ -z "$($RP ro.boot.vbmeta.public_key_digest 2>/dev/null)" ] && \
    $RP -n ro.boot.vbmeta.public_key_digest "e34e9d3145f8c34471e0a7c5ae61aa5119e5c0308be4a701952d8eb4889dffe8"
  [ "$($RP ro.boot.verifiedbootstate 2>/dev/null)" != "green" ] && $RP -n ro.boot.verifiedbootstate green
  [ "$($RP ro.boot.flash.locked 2>/dev/null)" != "1" ] && $RP -n ro.boot.flash.locked 1
  [ "$($RP ro.boot.vbmeta.device_state 2>/dev/null)" != "locked" ] && $RP -n ro.boot.vbmeta.device_state locked
  [ "$($RP sys.oem_unlock_allowed 2>/dev/null)" != "0" ] && $RP -n sys.oem_unlock_allowed 0
fi

# Ensure Tricky Store target.txt keeps GMS & Vending in Leaf Hack mode (no '!' on Android 17)
TARGET_FILE="/data/adb/tricky_store/target.txt"
if [ -f "$TARGET_FILE" ]; then
  if grep -qE '^(com\.google\.android\.gms|com\.android\.vending)!$' "$TARGET_FILE"; then
    sed -i 's/^com\.google\.android\.gms!$/com.google.android.gms/' "$TARGET_FILE"
    sed -i 's/^com\.android\.vending!$/com.android.vending/' "$TARGET_FILE"
    echo "Normalized Tricky Store target.txt back to Leaf Hack mode."
  fi
fi

# Fix upstream typo in PlayIntegrityFix post-fs-data.sh if present ($PROPERTIES -> $PROPS)
PIF_PFD="/data/adb/modules/playintegrityfix/post-fs-data.sh"
if [ -f "$PIF_PFD" ] && grep -q 'echo "\$PROPERTIES"' "$PIF_PFD"; then
  sed -i 's/echo "\$PROPERTIES"/echo "\$PROPS"/' "$PIF_PFD"
  echo "Patched PlayIntegrityFix post-fs-data.sh typo (\$PROPERTIES -> \$PROPS)."
fi

echo "Verify: vbmeta.digest=$(getprop ro.boot.vbmeta.digest)"
echo "Verify: verifiedbootstate=$(getprop ro.boot.verifiedbootstate) flash.locked=$(getprop ro.boot.flash.locked)"
echo "Verify: ro.product.name=$(getprop ro.product.name) ro.build.flavor=$(getprop ro.build.flavor)"
echo "Verify: pihooks.gms_props=$(getprop persist.sys.pihooks.disable.gms_props) key_attest_block=$(getprop persist.sys.pihooks.disable.gms_key_attestation_block)"
