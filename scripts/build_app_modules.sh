#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
root=$PWD
android_jar=${ANDROID_JAR:-${PREFIX:-/usr}/share/java/android.jar}
d8=${D8:-d8}
cxx=${CXX:-clang++}
strip=${STRIP:-llvm-strip}
vendor_dir="$root/build/vendor"
repo=ThenGB/pixelos17-muyu-fixes
native_only=false
if [[ ${1:-} == --native-only ]]; then
    native_only=true
    shift
fi
if [[ $# == 0 ]]; then
    set -- muyu-mi-canvas muyu-wps-pc
fi

build_module() {
    local name=$1 source="$root/modules/$1" work="$root/build/$1"
    local java_dir jni native header symbol base_release base_zip version module_id
    case "$name" in
        muyu-mi-canvas)
            java_dir=palm_hook/java
            jni=palm_hook/jni
            native=main.cpp
            header=dex_payload.h
            symbol=kDexPayload
            base_release=v2.13.0
            base_zip=muyu_mi_canvas-v1.2.1.zip
            ;;
        muyu-wps-pc)
            java_dir=helper-src
            jni=jni
            native=wps_zygisk.cpp
            header=mw_helper_dex.h
            symbol=kMwHelperDex
            base_release=v2.9.0
            base_zip=muyu_wps_pc-v1.0.0.zip
            ;;
        *) echo "Unknown module: $name" >&2; return 1 ;;
    esac

    rm -rf "$work/classes" "$work/dex"
    mkdir -p "$work/classes" "$work/dex" "$work/zygisk"
    local -a java_files classes
    mapfile -t java_files < <(find "$source/$java_dir" -name '*.java' | sort)
    javac --release 11 -cp "$android_jar" -d "$work/classes" "${java_files[@]}"
    mapfile -t classes < <(find "$work/classes" -name '*.class' | sort)
    "$d8" --min-api 30 --lib "$android_jar" --output "$work/dex" "${classes[@]}"
    python3 - "$work/dex/classes.dex" "$work/$header" "$symbol" <<'PY'
import sys
from pathlib import Path

dex, header, symbol = sys.argv[1:]
data = Path(dex).read_bytes()
with Path(header).open("w") as out:
    out.write("#pragma once\n#include <stddef.h>\n#include <stdint.h>\n\n")
    out.write(f"static const uint8_t {symbol}[] = {{\n")
    for offset in range(0, len(data), 16):
        out.write("    " + ", ".join(f"0x{byte:02x}" for byte in data[offset:offset + 16]) + ",\n")
    out.write("};\n")
    out.write(f"static const size_t {symbol}Size = sizeof({symbol});\n")
PY
    "$cxx" -std=c++17 -O2 -fPIC -shared -fvisibility=hidden -fno-exceptions -fno-rtti \
        -I"$work" -I"$source/$jni" "$source/$jni/$native" -llog -ldl \
        -nostdlib++ -o "$work/zygisk/arm64-v8a.so"
    "$strip" --strip-unneeded "$work/zygisk/arm64-v8a.so"
    if [[ $name == muyu-wps-pc ]]; then
        mkdir -p "$work/bin"
        "$cxx" -std=c++17 -O2 "$source/daemon/muyu_mslgd.cpp" -llog \
            -nostdlib++ -o "$work/bin/muyu_mslgd"
        "$strip" --strip-unneeded "$work/bin/muyu_mslgd"
    fi
    "$native_only" && return 0

    mkdir -p "$vendor_dir" "$root/dist"
    if [[ ! -f "$vendor_dir/$base_zip" ]]; then
        gh release download "$base_release" --repo "$repo" --pattern "$base_zip" --dir "$vendor_dir"
    fi
    (
        cd "$vendor_dir"
        awk -v name="$base_zip" '$2 == name' "$root/scripts/app-payloads.sha256" | sha256sum --check
    )
    version=$(sed -n 's/^version=//p' "$source/module.prop")
    module_id=$(sed -n 's/^id=//p' "$source/module.prop")
    python3 scripts/pack_app_module.py "$vendor_dir/$base_zip" "$source" "$work" \
        "$root/dist/$module_id-$version.zip"
}

for module in "$@"; do
    build_module "$module"
done
