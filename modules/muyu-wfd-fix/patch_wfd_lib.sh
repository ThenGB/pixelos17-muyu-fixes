#!/system/bin/sh
# Patches Android 17 BufferQueueConsumer::releaseBuffer(int, uint64_t, const sp<Fence>&)
# calling convention inside /system_ext/lib64/libwfdavenhancements.so.
# Usage: sh patch_wfd_lib.sh <src_so> <dst_so> <sha_file>
SRC_LIB="$1"
DST_LIB="$2"
SHA_FILE="$3"

ORIG_HEX="e3031faae4031faa00013fd6"
PATCH_HEX="e30305aae4031faa00013fd6"

[ -f "$SRC_LIB" ] || return 1

CUR_SHA=$(sha256sum "$SRC_LIB" 2>/dev/null | cut -d' ' -f1)
if [ -f "$DST_LIB" ] && [ -f "$SHA_FILE" ]; then
  SAVED_SHA=$(cat "$SHA_FILE" 2>/dev/null)
  if [ "$CUR_SHA" = "$SAVED_SHA" ]; then
    return 0
  fi
fi

HEX_TMP="${DST_LIB}.hex.tmp"
PATCH_TMP="${DST_LIB}.patch.tmp"

xxd -p "$SRC_LIB" | tr -d '\n' > "$HEX_TMP"
ORIG_COUNT=$(grep -o "$ORIG_HEX" "$HEX_TMP" | wc -l | tr -d ' ')
PATCH_COUNT=$(grep -o "$PATCH_HEX" "$HEX_TMP" | wc -l | tr -d ' ')

if [ "$ORIG_COUNT" -ge 1 ]; then
  sed "s/$ORIG_HEX/$PATCH_HEX/g" "$HEX_TMP" > "$PATCH_TMP"
  xxd -r -p "$PATCH_TMP" > "$DST_LIB"
  ORIG_SZ=$(wc -c < "$SRC_LIB" | tr -d ' ')
  NEW_SZ=$(wc -c < "$DST_LIB" | tr -d ' ')
  VERIFY_COUNT=$(xxd -p "$DST_LIB" | tr -d '\n' | grep -o "$PATCH_HEX" | wc -l | tr -d ' ')
  REMAIN_COUNT=$(xxd -p "$DST_LIB" | tr -d '\n' | grep -o "$ORIG_HEX" | wc -l | tr -d ' ')
  rm -f "$HEX_TMP" "$PATCH_TMP"
  if [ "$ORIG_SZ" != "$NEW_SZ" ] || [ "$REMAIN_COUNT" != "0" ] || [ "$VERIFY_COUNT" -lt "$ORIG_COUNT" ]; then
    rm -f "$DST_LIB"
    return 2
  fi
  echo "$CUR_SHA" > "$SHA_FILE"
  return 0
elif [ "$PATCH_COUNT" -ge 2 ]; then
  cp -f "$SRC_LIB" "$DST_LIB"
  rm -f "$HEX_TMP" "$PATCH_TMP"
  return 0
else
  rm -f "$HEX_TMP" "$PATCH_TMP"
  return 3
fi
