#!/system/bin/sh
# Early-boot bind-mounts (compatible with KernelSU-Next without metamodule, Magisk, APatch)
MODDIR="${0%/*}"
SRC_LIB="/system_ext/lib64/libwfdavenhancements.so"
DST_LIB="$MODDIR/files/libwfdavenhancements.so"
SHA_FILE="$MODDIR/files/stock_lib.sha256"
WFD_XML="$MODDIR/files/wfdconfig.xml"
LOG="/data/local/tmp/muyu_wfd_fix_early.log"

{
  echo "[post-fs-data] muyu_wfd_fix starting"

  # Auto-repatch if ROM updated /system_ext/lib64/libwfdavenhancements.so via OTA
  if [ -f "$SRC_LIB" ]; then
    sh "$MODDIR/patch_wfd_lib.sh" "$SRC_LIB" "$DST_LIB" "$SHA_FILE"
    RC=$?
    echo "  patch_wfd_lib rc=$RC"
  fi

  if [ -f "$DST_LIB" ]; then
    chmod 0644 "$DST_LIB"
    chcon u:object_r:system_lib_file:s0 "$DST_LIB" 2>/dev/null || true
    mount --bind "$DST_LIB" "$SRC_LIB"
    echo "  bind-mounted $SRC_LIB rc=$?"
  fi

  if [ -f "$WFD_XML" ] && [ -f /vendor/etc/wfdconfig.xml ]; then
    chmod 0644 "$WFD_XML"
    chcon u:object_r:vendor_configs_file:s0 "$WFD_XML" 2>/dev/null || true
    mount --bind "$WFD_XML" /vendor/etc/wfdconfig.xml
    echo "  bind-mounted /vendor/etc/wfdconfig.xml rc=$?"
  fi
} > "$LOG" 2>&1
