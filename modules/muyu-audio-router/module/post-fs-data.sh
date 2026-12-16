#!/system/bin/sh
# Bind-mount True Bit-Perfect USB & multi-rate BT A2DP AudioPolicy XMLs before audioserver starts.
# Works seamlessly both with KernelSU metamodules (overlayfs/magic_mount) and pure KernelSU-Next without metamodule.
MODDIR="${0%/*}"

bind_vendor_xml() {
  SRC="$1"
  DST="$2"
  [ -f "$SRC" ] && [ -f "$DST" ] || return 0
  grep -q " $DST " /proc/mounts 2>/dev/null && return 0
  chmod 0644 "$SRC" 2>/dev/null || true
  chcon u:object_r:vendor_configs_file:s0 "$SRC" 2>/dev/null || true
  mount --bind "$SRC" "$DST" 2>/dev/null || true
}

bind_vendor_lib() {
  SRC="$1"
  DST="$2"
  [ -f "$SRC" ] && [ -f "$DST" ] || return 0
  grep -q " $DST " /proc/mounts 2>/dev/null && return 0
  chmod 0644 "$SRC" 2>/dev/null || true
  chcon u:object_r:vendor_file:s0 "$SRC" 2>/dev/null || true
  mount --bind "$SRC" "$DST" 2>/dev/null || true
}

for _rel in \
  "vendor/etc/usbv2_audio_policy_configuration.xml" \
  "vendor/etc/usb_audio_policy_configuration.xml" \
  "vendor/etc/audio/sku_cliffs/audio_policy_configuration.xml"
do
  if [ -f "$MODDIR/$_rel" ]; then
    bind_vendor_xml "$MODDIR/$_rel" "/$_rel"
  else
    bind_vendor_xml "$MODDIR/system/$_rel" "/$_rel"
  fi
done

if [ -f "$MODDIR/vendor/lib64/libalsautilsv2.so" ]; then
  bind_vendor_lib "$MODDIR/vendor/lib64/libalsautilsv2.so" "/vendor/lib64/libalsautilsv2.so"
elif [ -f "$MODDIR/system/vendor/lib64/libalsautilsv2.so" ]; then
  bind_vendor_lib "$MODDIR/system/vendor/lib64/libalsautilsv2.so" "/vendor/lib64/libalsautilsv2.so"
fi
