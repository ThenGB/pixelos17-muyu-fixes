#!/system/bin/sh
# Runs early in post-fs-data BEFORE zygote64 / keystore2 / TrickyStore / system_server start:
#  1. Bootloop guard (auto-disable after 3 incomplete boots)
#  2. Restores valid ro.boot.vbmeta.digest, public_key_digest & Verified Boot locked/green props
#  3. Fixes PixelOS custom_muyu product name mismatch (prevents KeyMint CANNOT_ATTEST_IDS)
#     and strips userdebug/eng leaks from system build props
#  4. Unconditionally disables PixelOS PropImitationHooks (fixes post-reboot Integrity drop)

MODDIR="${0%/*}"
LOGDIR="$MODDIR/runtime"
LOG="$LOGDIR/boot.log"
mkdir -p "$LOGDIR"
exec >> "$LOG" 2>&1

echo "=== [post-fs-data] $(date) ==="

# 1. Bootloop protection
COUNT_FILE="$MODDIR/.boot_count"
COUNT=0
[ -f "$COUNT_FILE" ] && COUNT="$(cat "$COUNT_FILE" 2>/dev/null)"
case "$COUNT" in
  ''|*[!0-9]*) COUNT=0 ;;
esac
COUNT=$((COUNT + 1))
echo "$COUNT" > "$COUNT_FILE"
if [ "$COUNT" -ge 3 ]; then
  echo "BOOTLOOP GUARD TRIGGERED (count=$COUNT) - disabling module!"
  touch "$MODDIR/disable"
  exit 0
fi

if command -v resetprop >/dev/null 2>&1; then
  RP="resetprop"
elif [ -x /data/adb/ksu/bin/resetprop ]; then
  RP="/data/adb/ksu/bin/resetprop"
elif [ -x /data/adb/magisk/resetprop ]; then
  RP="/data/adb/magisk/resetprop"
else
  echo "ERROR: resetprop not found"
  exit 0
fi

rp_if_diff() {
  local name="$1"
  local expected="$2"
  local cur="$($RP "$name" 2>/dev/null)"
  if [ "$cur" != "$expected" ]; then
    $RP -n "$name" "$expected"
  fi
}

# 2. Restore Verified Boot digest & locked/green state props
if [ -s /data/adb/boot_hash ]; then
  HASH_VAL="$(grep -v '^#' /data/adb/boot_hash | tr -d '[:space:]' | tr '[:upper:]' '[:lower:]')"
  if [ "${#HASH_VAL}" -eq 64 ]; then
    rp_if_diff ro.boot.vbmeta.digest "$HASH_VAL"
    echo "Set ro.boot.vbmeta.digest=${HASH_VAL}"
  fi
fi

# Ensure public key digest is non-empty for Key Attestation / Tricky Store
CUR_PKD="$($RP ro.boot.vbmeta.public_key_digest 2>/dev/null)"
if [ -z "$CUR_PKD" ]; then
  $RP -n ro.boot.vbmeta.public_key_digest "e34e9d3145f8c34471e0a7c5ae61aa5119e5c0308be4a701952d8eb4889dffe8"
fi

rp_if_diff ro.boot.verifiedbootstate green
rp_if_diff vendor.boot.verifiedbootstate green
rp_if_diff ro.boot.flash.locked 1
rp_if_diff ro.boot.vbmeta.device_state locked
rp_if_diff vendor.boot.vbmeta.device_state locked
rp_if_diff ro.boot.veritymode enforcing
rp_if_diff ro.secureboot.lockstate locked
rp_if_diff ro.boot.warranty_bit 0
rp_if_diff sys.oem_unlock_allowed 0

# 3. Fix PixelOS custom_muyu product name mismatch (prevents KeyMint Error::Km(CANNOT_ATTEST_IDS))
#    Must run before zygote64 caches Build.PRODUCT
for P in \
  ro.product.name \
  ro.product.odm.name \
  ro.product.product.name \
  ro.product.system.name \
  ro.product.system_dlkm.name \
  ro.product.system_ext.name \
  ro.product.vendor.name \
  ro.product.vendor_dlkm.name; do
  CUR="$($RP "$P" 2>/dev/null)"
  case "$CUR" in
    custom_muyu|lineage_muyu|aosp_muyu|pixelos_muyu)
      $RP -n "$P" muyu_global
      ;;
  esac
done

# Strip userdebug / custom_muyu leaks in build flavor, fingerprint, type, and tags
CUR_FLAVOR="$($RP ro.build.flavor 2>/dev/null)"
case "$CUR_FLAVOR" in
  *custom_muyu*|*userdebug*|*eng*)
    $RP -n ro.build.flavor muyu_global-user
    ;;
esac

BASE_FP="$($RP ro.build.fingerprint 2>/dev/null)"
SYS_FP="$($RP ro.system.build.fingerprint 2>/dev/null)"
case "$SYS_FP" in
  *custom_muyu*|*userdebug*|*eng.*)
    [ -n "$BASE_FP" ] && $RP -n ro.system.build.fingerprint "$BASE_FP"
    ;;
esac

for P in $($RP | grep -oE '^\[ro(\.[^.]+)?\.build\.type\]' | tr -d '[]'); do
  rp_if_diff "$P" user
done
for P in $($RP | grep -oE '^\[ro(\.[^.]+)?\.build\.tags\]' | tr -d '[]'); do
  rp_if_diff "$P" release-keys
done
rp_if_diff ro.debuggable 0
rp_if_diff ro.force.debuggable 0
rp_if_diff ro.secure 1
rp_if_diff ro.adb.secure 1

# 4. Unconditionally disable PixelOS PropImitationHooks BEFORE system_server & zygote64 start
#    (PIF's own post-fs-data.sh skips this when persist.sys.pihooks.* is absent and gms_certified_props.json is missing)
$RP -n -p persist.sys.pihooks.disable.gms_props true
$RP -n -p persist.sys.pihooks.disable.gms_key_attestation_block true

# Rebuild abnormal property areas cleanly
$RP -c >/dev/null 2>&1 || true

echo "Applied Verified Boot, product name (muyu_global), build props, and PixelOS pihooks overrides."
