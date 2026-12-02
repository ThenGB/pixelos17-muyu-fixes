#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ANDROID_JAR="${ANDROID_JAR:-/data/data/com.termux/files/usr/share/java/android.jar}"
OUT="$ROOT/dist"
mkdir -p "$OUT"

pack_zip() {
  local mod_dir="$1"
  local zip_path="$2"
  python3 - "$mod_dir" "$zip_path" << 'EOF'
import os, sys, zipfile
mod_dir, out_zip = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED) as z:
    for root, _, files in os.walk(mod_dir):
        for f in sorted(files):
            full = os.path.join(root, f)
            rel = os.path.relpath(full, mod_dir)
            info = zipfile.ZipInfo(rel)
            info.compress_type = zipfile.ZIP_DEFLATED
            mode = 0o755 if rel.endswith(".sh") else 0o644
            info.external_attr = (0o100000 | mode) << 16
            with open(full, "rb") as fh:
                z.writestr(info, fh.read())
print("Built:", out_zip, os.path.getsize(out_zip), "bytes")
EOF
}

build_zygisk_module() {
  local name="$1"
  local java_src="$2"
  local pkg_rel="$3"
  local out_zip="$4"
  local base="$ROOT/modules/$name"
  local tmp="$ROOT/build/$name"

  rm -rf "$tmp"
  mkdir -p "$tmp/classes" "$tmp/dex" "$tmp/module/zygisk"
  cp -r "$base/module/." "$tmp/module/"

  javac -source 11 -target 11 -cp "$ANDROID_JAR" -d "$tmp/classes" "$base/$java_src"
  d8 --min-api 30 --lib "$ANDROID_JAR" --output "$tmp/dex" "$tmp/classes/$pkg_rel"/*.class

  python3 - "$tmp/dex/classes.dex" "$tmp/dex_payload.h" << 'EOF'
import sys
with open(sys.argv[1], "rb") as f:
    data = f.read()
with open(sys.argv[2], "w") as out:
    out.write("#pragma once\n#include <stdint.h>\n#include <stddef.h>\n\n")
    out.write(f"static const unsigned char kDexPayload[{len(data)}] = {{\n")
    for i in range(0, len(data), 16):
        out.write("    " + ", ".join(f"0x{b:02x}" for b in data[i:i+16]) + ",\n")
    out.write("};\n")
    out.write(f"static const size_t kDexPayloadSize = {len(data)};\n")
EOF

  clang++ -std=c++17 -O2 -fPIC -shared \
    -fno-exceptions -fno-rtti -nostdlib++ \
    -fvisibility=hidden -fvisibility-inlines-hidden \
    -Wl,--gc-sections -Wl,--exclude-libs,ALL \
    -I"$tmp" -I"$base/jni" \
    "$base/jni/main.cpp" \
    -llog -lc \
    -o "$tmp/module/zygisk/arm64-v8a.so"

  llvm-strip --strip-unneeded "$tmp/module/zygisk/arm64-v8a.so" 2>/dev/null || true
  pack_zip "$tmp/module" "$out_zip"
}

pack_zip "$ROOT/modules/muyu-keyboard-auth-fix/module" "$OUT/muyu-keyboard-auth-fix-v1.0.0.zip"
pack_zip "$ROOT/modules/muyu-integrity-fix/module"     "$OUT/muyu-integrity-fix-v1.1.0.zip"
build_zygisk_module "muyu-bt-codec-ui" "java/com/muyu/btcodecui/ZygiskEntry.java" "com/muyu/btcodecui" "$OUT/muyu-bt-codec-ui-zygisk-v1.0.0.zip"
build_zygisk_module "muyu-kbd-osd"     "java/com/muyu/kbdosd/KbdOsdEntry.java"    "com/muyu/kbdosd"    "$OUT/muyu-kbd-osd-zygisk-v1.0.0.zip"

(cd "$OUT" && sha256sum *.zip > SHA256SUMS.txt && cat SHA256SUMS.txt)
