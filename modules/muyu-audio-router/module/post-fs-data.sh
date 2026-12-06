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

bind_vendor_xml "$MODDIR/system/vendor/etc/usbv2_audio_policy_configuration.xml" "/vendor/etc/usbv2_audio_policy_configuration.xml"
bind_vendor_xml "$MODDIR/system/vendor/etc/usb_audio_policy_configuration.xml" "/vendor/etc/usb_audio_policy_configuration.xml"
bind_vendor_xml "$MODDIR/system/vendor/etc/audio/sku_cliffs/audio_policy_configuration.xml" "/vendor/etc/audio/sku_cliffs/audio_policy_configuration.xml"
