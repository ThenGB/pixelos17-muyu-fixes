#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
ANDROID_JAR="/data/data/com.termux/files/usr/share/java/android.jar"
NAT="$ROOT/native"
BUILD="$ROOT/build"
DIST="$ROOT/dist"
KEYSTORE="$BUILD/debug.jks"
VER=$(grep '^version=' "$ROOT/module/module.prop" | cut -d= -f2)

rm -rf "$BUILD/native" "$BUILD/daemon_cls" "$BUILD/app_cls" "$BUILD/gen" "$BUILD/res_flat" "$BUILD/staging"
mkdir -p "$BUILD/native" "$BUILD/daemon_cls" "$BUILD/app_cls" "$BUILD/gen" "$BUILD/res_flat" "$BUILD/staging" "$DIST"

echo "=== 1. Compiling Native ARM64 NEON+LTO Engine (SM8635 Cortex-X4 tuned) ==="
CFLAGS_OPT="-O3 -march=armv8.2-a+simd+crc+crypto -mtune=cortex-x4 -flto -fPIC"
for f in "$NAT/third_party/enet/"*.c; do
  clang $CFLAGS_OPT -DHAS_SOCKLEN_T -DHAS_FCNTL -DHAS_POLL -DHAS_GETADDRINFO -DHAS_GETNAMEINFO -DHAS_INET_PTON -DHAS_INET_NTOP -DHAS_MSGHDR_FLAGS \
    -I"$NAT/third_party/enet/include" -c "$f" -o "$BUILD/native/$(basename "$f" .c).o"
done
clang $CFLAGS_OPT -I"$NAT/third_party/nanors" -I"$NAT/third_party/nanors/deps/obl" \
  -c "$NAT/third_party/nanors/rs.c" -o "$BUILD/native/rs.o"
clang $CFLAGS_OPT -I"$NAT/third_party/nanors" -I"$NAT/third_party/nanors/deps/obl" \
  -c "$NAT/third_party/nanors/deps/obl/oblas_lite.c" -o "$BUILD/native/oblas_lite.o"
clang $CFLAGS_OPT -I"$NAT/third_party/nanors" -I"$NAT/third_party/nanors/deps/obl" \
  -c "$NAT/third_party/nanors/deps/obl/oblas_common.c" -o "$BUILD/native/oblas_common.o"
clang++ -std=c++17 $CFLAGS_OPT -fno-exceptions -fno-rtti \
  -I"$NAT/third_party/enet/include" -I"$NAT/third_party/nanors" -I"$NAT/third_party/nanors/deps/obl" \
  -c "$NAT/muyu_sunshine_jni.cpp" -o "$BUILD/native/muyu_sunshine_jni.o"
clang++ -shared -fPIC -flto -nostdlib++ -Wl,-s -Wl,--gc-sections \
  "$BUILD/native/"*.o -llog -ldl -lm \
  -o "$BUILD/libmuyu_sunshine.so"

echo "=== 2. Compiling SunshineHostDaemon (sunshined.jar) ==="
javac -source 11 -target 11 -classpath "$ANDROID_JAR" -d "$BUILD/daemon_cls" \
  "$ROOT/daemon/com/muyu/sunshine/daemon/"*.java
d8 --min-api 34 --lib "$ANDROID_JAR" --output "$BUILD/sunshined.jar" \
  $(find "$BUILD/daemon_cls" -name "*.class")

echo "=== 3. Compiling Android Resources with aapt2 ==="
aapt2 compile --dir "$ROOT/app/res" -o "$BUILD/res_flat/res.zip"
aapt2 link \
  -I /system/framework/framework-res.apk \
  --manifest "$ROOT/app/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  --min-sdk-version 34 \
  --target-sdk-version 35 \
  -o "$BUILD/app_unaligned.apk" \
  "$BUILD/res_flat/res.zip"

echo "=== 4. Compiling & Dexing MuyuSunshineHost.apk ==="
javac -source 11 -target 11 -classpath "$ANDROID_JAR" -d "$BUILD/app_cls" \
  $(find "$BUILD/gen" "$ROOT/app/src" -name "*.java")
d8 --min-api 34 --lib "$ANDROID_JAR" --output "$BUILD/app_dex.zip" \
  $(find "$BUILD/app_cls" -name "*.class")

python3 - "$BUILD/app_unaligned.apk" "$BUILD/app_dex.zip" "$BUILD/app_unsigned.apk" <<'PY'
import sys, zipfile
base, dex_zip, out = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(out, "w") as zout:
    with zipfile.ZipFile(base, "r") as zb:
        for info in zb.infolist():
            data = zb.read(info.filename)
            ct = zipfile.ZIP_STORED if info.filename == "resources.arsc" else info.compress_type
            zi = zipfile.ZipInfo(info.filename)
            zi.compress_type = ct
            zout.writestr(zi, data)
    with zipfile.ZipFile(dex_zip, "r") as zd:
        for info in zd.infolist():
            if info.filename.endswith(".dex"):
                zi = zipfile.ZipInfo(info.filename)
                zi.compress_type = zipfile.ZIP_DEFLATED
                zout.writestr(zi, zd.read(info.filename))
PY

if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android -keypass android \
    -alias muyu -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Muyu,OU=SunshineHost,O=Muyu,L=ID,S=ID,C=ID" >/dev/null 2>&1
fi
apksigner sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias muyu --out "$BUILD/MuyuSunshineHost.apk" "$BUILD/app_unsigned.apk"
apksigner verify "$BUILD/MuyuSunshineHost.apk"

echo "=== 5. Packaging muyu-sunshine-host-${VER}.zip ==="
cp -r "$ROOT/module/." "$BUILD/staging/"
mkdir -p "$BUILD/staging/lib" "$BUILD/staging/daemon" "$BUILD/staging/app"
cp "$BUILD/libmuyu_sunshine.so" "$BUILD/staging/lib/libmuyu_sunshine.so"
cp "$BUILD/sunshined.jar" "$BUILD/staging/daemon/sunshined.jar"
cp "$BUILD/MuyuSunshineHost.apk" "$BUILD/staging/app/MuyuSunshineHost.apk"
chmod 0755 "$BUILD/staging/customize.sh" "$BUILD/staging/service.sh" "$BUILD/staging/uninstall.sh" \
           "$BUILD/staging/lib/libmuyu_sunshine.so" \
           "$BUILD/staging/META-INF/com/google/android/update-binary"

OUT_ZIP="$DIST/muyu-sunshine-host-${VER}.zip"
rm -f "$OUT_ZIP" "$DIST/SHA256SUMS.txt"
python3 - "$BUILD/staging" "$OUT_ZIP" <<'PY'
import os, sys, zipfile
src, out = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for root, dirs, files in os.walk(src):
        dirs.sort()
        for f in sorted(files):
            full = os.path.join(root, f)
            arc = os.path.relpath(full, src)
            info = zipfile.ZipInfo(arc)
            st = os.stat(full)
            info.external_attr = (st.st_mode & 0xFFFF) << 16
            ct = zipfile.ZIP_STORED if arc.endswith(".apk") else zipfile.ZIP_DEFLATED
            with open(full, "rb") as fp:
                z.writestr(info, fp.read(), ct)
print(f"Built {out} ({os.path.getsize(out)} bytes)")
PY
(cd "$DIST" && sha256sum "$(basename "$OUT_ZIP")" > SHA256SUMS.txt && cat SHA256SUMS.txt)
