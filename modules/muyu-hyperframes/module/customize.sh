#!/system/bin/sh
SKIPUNZIP=0

ui_print "=============================================="
ui_print "  Muyu HyperFrames Engine v1.0.0 (HeyGen Port)"
ui_print "  Target: Xiaomi Pad 7 Pro (muyu / arm64-v8a) "
ui_print "=============================================="

ARCH=$(getprop ro.product.cpu.abi)
case "$ARCH" in
  arm64*) ui_print "- Architecture verified: $ARCH" ;;
  *) abort "! Unsupported architecture: $ARCH (arm64-v8a required)" ;;
esac

HF_BASE="/data/adb/hyperframes"
mkdir -p "$HF_BASE/bin" "$HF_BASE/repo" "$HF_BASE/runtime" "$HF_BASE/npm-prefix" \
         "$HF_BASE/tmp" "$HF_BASE/logs" "$HF_BASE/state" "$HF_BASE/prev"

if [ ! -f "$HF_BASE/config.env" ]; then
  cat > "$HF_BASE/config.env" << 'CFG'
# Muyu HyperFrames Auto-Update & Render Configuration
AUTO_UPDATE=1
UPDATE_INTERVAL_SEC=21600
UPDATE_MODE=npm
UPSTREAM_REPO=heygen-com/hyperframes
NODE_MIN_MAJOR=22
RENDER_WORKERS=2
RENDER_DIR=/sdcard/HyperFrames/renders
PROJECTS_DIR=/sdcard/HyperFrames/projects
QUEUE_DIR=/sdcard/HyperFrames/queue
CFG
  ui_print "- Created default config: $HF_BASE/config.env"
else
  ui_print "- Preserved existing config: $HF_BASE/config.env"
fi

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/action.sh" 0 0 0755
set_perm "$MODPATH/system/bin/hyperframes" 0 0 0755
set_perm "$MODPATH/system/bin/hyperframes-update" 0 0 0755
set_perm "$MODPATH/system/bin/hyperframes-render" 0 0 0755

ui_print "- Installed CLI: hyperframes, hyperframes-update, hyperframes-render"
ui_print "- Reboot to activate auto-update service, or run 'hyperframes-update --apply'."
