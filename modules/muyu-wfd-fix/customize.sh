#!/system/bin/sh
# Muyu Wireless Display / Miracast Cast Fix & Optimizer (v1.0.0)

SRC_LIB="/system_ext/lib64/libwfdavenhancements.so"
DST_LIB="$MODPATH/files/libwfdavenhancements.so"
SHA_FILE="$MODPATH/files/stock_lib.sha256"

ui_print "================================================="
ui_print "  Muyu Wireless Display / Miracast Fix v1.0.0"
ui_print "================================================="

if [ ! -f "$SRC_LIB" ]; then
  abort "! Missing $SRC_LIB — this module requires QTI WFD stack."
fi

mkdir -p "$MODPATH/files"
chmod 0755 "$MODPATH/patch_wfd_lib.sh"

ui_print "- Patching $SRC_LIB for Android 17 BufferQueueConsumer::releaseBuffer ABI..."
if ! sh "$MODPATH/patch_wfd_lib.sh" "$SRC_LIB" "$DST_LIB" "$SHA_FILE"; then
  abort "! Failed to patch $SRC_LIB (unexpected opcode layout or size mismatch)."
fi

PATCH_CNT=$(xxd -p "$DST_LIB" | tr -d '\n' | grep -o "e30305aae4031faa00013fd6" | wc -l | tr -d ' ')
NEW_SZ=$(wc -c < "$DST_LIB" | tr -d ' ')
ui_print "- Verified patched libwfdavenhancements.so ($NEW_SZ bytes, $PATCH_CNT releaseBuffer sites fixed)"
ui_print "- Staged optimized wfdconfig.xml (TurboMode, QP 18-36, 24 Mbps 1080p60, 2s IDR, 320k AAC, non-HDCP DS)"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/patch_wfd_lib.sh" 0 0 0755
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$DST_LIB" 0 0 0644 u:object_r:system_lib_file:s0
set_perm "$MODPATH/files/wfdconfig.xml" 0 0 0644 u:object_r:vendor_configs_file:s0

ui_print "- Installation complete! Reboot to activate Wireless Display fix."
