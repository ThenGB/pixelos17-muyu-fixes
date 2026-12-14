#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
MOD_DIR="$SCRIPT_DIR/module"
VERSION=$(grep '^version=' "$MOD_DIR/module.prop" | cut -d= -f2)
OUT_ZIP="$SCRIPT_DIR/muyu-hyperframes-${VERSION}.zip"

chmod 755 "$MOD_DIR/customize.sh" "$MOD_DIR/service.sh" "$MOD_DIR/action.sh" \
          "$MOD_DIR/META-INF/com/google/android/update-binary" \
          "$MOD_DIR/system/bin/hyperframes" \
          "$MOD_DIR/system/bin/hyperframes-update" \
          "$MOD_DIR/system/bin/hyperframes-render"

rm -f "$OUT_ZIP"
(cd "$MOD_DIR" && zip -r9 "$OUT_ZIP" .)
sha256sum "$OUT_ZIP"
echo "Built: $OUT_ZIP"
