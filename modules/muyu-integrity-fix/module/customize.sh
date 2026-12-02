#!/system/bin/sh
ui_print "============================================="
ui_print " muyu Play Integrity STRONG Fix (PixelOS 17)"
ui_print " v1.1.0 - Target: Xiaomi Pad 7 Pro (muyu)"
ui_print "============================================="

SDK="$(getprop ro.build.version.sdk)"
DEV="$(getprop ro.product.device)"
ui_print "- Detected SDK: ${SDK}, Device: ${DEV}"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755

# 1. Ensure /data/adb/boot_hash exists with a valid 64-char hex digest (never overwrite existing)
if [ ! -s /data/adb/boot_hash ]; then
  SLOT="$(getprop ro.boot.slot_suffix)"
  VBMETA_DEV="/dev/block/by-name/vbmeta${SLOT}"
  HASH=""
  if [ -e "$VBMETA_DEV" ]; then
    HASH="$(dd if="$VBMETA_DEV" bs=4096 count=16 2>/dev/null | sha256sum | awk '{print $1}')"
  fi
  if [ "${#HASH}" -ne 64 ]; then
    HASH="$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')"
  fi
  echo "$HASH" > /data/adb/boot_hash
  chmod 0644 /data/adb/boot_hash
  ui_print "- Generated /data/adb/boot_hash ($HASH)"
else
  ui_print "- Preserved existing /data/adb/boot_hash"
fi

# 2. Align Tricky Store target.txt (Leaf Hack mode: no '!' on gms/vending for Android 17 osVersion=170000)
TS_DIR="/data/adb/tricky_store"
mkdir -p "$TS_DIR"

TARGET_FILE="$TS_DIR/target.txt"
if [ ! -f "$TARGET_FILE" ]; then
  cat > "$TARGET_FILE" << 'EOF'
com.android.vending
com.google.android.gms
io.github.vvb2060.keyattestation
EOF
  ui_print "- Created $TARGET_FILE (Leaf Hack mode)"
else
  sed -i 's/^com\.google\.android\.gms!$/com.google.android.gms/' "$TARGET_FILE"
  sed -i 's/^com\.android\.vending!$/com.android.vending/' "$TARGET_FILE"
  grep -qx "com.google.android.gms" "$TARGET_FILE" || echo "com.google.android.gms" >> "$TARGET_FILE"
  grep -qx "com.android.vending" "$TARGET_FILE" || echo "com.android.vending" >> "$TARGET_FILE"
  ui_print "- Normalized $TARGET_FILE to Leaf Hack mode (no '!')"
fi
chmod 0644 "$TARGET_FILE"

# 3. Sync security_patch.txt using newest patch between PIF (/data/adb/pif.prop) and ROM (never downgrade)
SP_FILE="$TS_DIR/security_patch.txt"
PATCH=""
for PIF_PROP in /data/adb/pif.prop /data/adb/modules/playintegrityfix/pif.prop; do
  if [ -f "$PIF_PROP" ]; then
    CAND="$(grep -E '^SECURITY_PATCH=' "$PIF_PROP" | head -n1 | cut -d'=' -f2 | tr -d '[:space:]')"
    if [ -n "$CAND" ]; then
      PATCH="$CAND"
      break
    fi
  fi
done
[ -z "$PATCH" ] && PATCH="$(getprop ro.build.version.security_patch)"

CUR_BOOT_PATCH=""
[ -f "$SP_FILE" ] && CUR_BOOT_PATCH="$(grep -E '^boot=' "$SP_FILE" | head -n1 | cut -d'=' -f2 | tr -d '[:space:]')"

if [ -n "$PATCH" ]; then
  NEW_NUM="$(echo "$PATCH" | tr -d '-')"
  CUR_NUM="$(echo "$CUR_BOOT_PATCH" | tr -d '-')"
  case "$CUR_NUM" in ''|*[!0-9]*) CUR_NUM=0 ;; esac
  case "$NEW_NUM" in ''|*[!0-9]*) NEW_NUM=0 ;; esac
  if [ "$NEW_NUM" -gt "$CUR_NUM" ] || [ ! -s "$SP_FILE" ]; then
    YYYYMM="$(echo "$PATCH" | cut -d'-' -f1,2 | tr -d '-')"
    cat > "$SP_FILE" << EOF
system=${YYYYMM}
boot=${PATCH}
vendor=${PATCH}
EOF
    chmod 0644 "$SP_FILE"
    ui_print "- Synced $SP_FILE (system=${YYYYMM}, boot/vendor=${PATCH})"
  else
    ui_print "- Preserved newer $SP_FILE (boot=${CUR_BOOT_PATCH})"
  fi
fi

# 4. Persistently disable PixelOS PropImitationHooks via property_service immediately
setprop persist.sys.pihooks.disable.gms_props true 2>/dev/null || true
setprop persist.sys.pihooks.disable.gms_key_attestation_block true 2>/dev/null || true
ui_print "- Persistently disabled PixelOS PropImitationHooks"

# 5. Patch upstream PlayIntegrityFix post-fs-data.sh typo if present
PIF_PFD="/data/adb/modules/playintegrityfix/post-fs-data.sh"
if [ -f "$PIF_PFD" ] && grep -q 'echo "\$PROPERTIES"' "$PIF_PFD"; then
  sed -i 's/echo "\$PROPERTIES"/echo "\$PROPS"/' "$PIF_PFD"
  ui_print "- Patched PlayIntegrityFix post-fs-data.sh typo"
fi

rm -f "$MODPATH/.boot_count"
ui_print "- NOTE: Ensure a valid keybox.xml is placed in /data/adb/tricky_store/keybox.xml"
ui_print "- Reboot to apply full reboot-persistent Play Integrity STRONG fix!"
