#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
ANDROID_JAR="/data/data/com.termux/files/usr/share/java/android.jar"
BUILD="$ROOT/build"
DIST="$ROOT/dist"
KEYSTORE="$BUILD/debug.jks"
VER=$(grep '^version=' "$ROOT/module/module.prop" | cut -d= -f2)

rm -rf "$BUILD/daemon_cls" "$BUILD/app_cls" "$BUILD/gen" "$BUILD/staging"
mkdir -p "$BUILD/daemon_cls" "$BUILD/app_cls" "$BUILD/gen" "$BUILD/staging/daemon" "$BUILD/staging/app" "$BUILD/staging/system/bin" "$DIST"

echo "=== 1. Compiling MuyuComputerUseDaemon (computer_used.jar) ==="
javac -source 11 -target 11 -classpath "$ANDROID_JAR" -d "$BUILD/daemon_cls" \
  "$ROOT/daemon/com/muyu/computeruse/daemon/"*.java
d8 --min-api 34 --lib "$ANDROID_JAR" --output "$BUILD/computer_used.jar" \
  $(find "$BUILD/daemon_cls" -name "*.class")

echo "=== 2. Compiling MuyuComputerUse.apk (Sidebar Overlay Companion) ==="
aapt2 link \
  -I /system/framework/framework-res.apk \
  --manifest "$ROOT/app/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  --min-sdk-version 34 \
  --target-sdk-version 35 \
  -o "$BUILD/app_unaligned.apk"

javac -source 11 -target 11 -classpath "$ANDROID_JAR" -d "$BUILD/app_cls" \
  $(find "$ROOT/app/src" -name "*.java")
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
                zout.writestr(info.filename, zd.read(info.filename), compress_type=zipfile.ZIP_DEFLATED)
PY

if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android -keypass android \
    -alias muyu -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Muyu,OU=Dev,O=Muyu,L=PNK,S=KB,C=ID" >/dev/null 2>&1
fi
cp -f "$BUILD/app_unsigned.apk" "$BUILD/app_aligned.apk"
apksigner sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$BUILD/MuyuComputerUse.apk" "$BUILD/app_aligned.apk"

echo "=== 3. Packaging Magisk/KernelSU Module ==="
cp "$ROOT/module/module.prop" "$ROOT/module/customize.sh" "$ROOT/module/service.sh" "$ROOT/module/uninstall.sh" "$BUILD/staging/"
cp "$ROOT/module/system/bin/muyu-cu" "$BUILD/staging/system/bin/muyu-cu"
cp "$BUILD/computer_used.jar" "$BUILD/staging/daemon/computer_used.jar"
cp "$BUILD/MuyuComputerUse.apk" "$BUILD/staging/app/MuyuComputerUse.apk"
chmod 0755 "$BUILD/staging/customize.sh" "$BUILD/staging/service.sh" "$BUILD/staging/uninstall.sh" "$BUILD/staging/system/bin/muyu-cu"

mkdir -p "$BUILD/staging/META-INF/com/google/android"
cat > "$BUILD/staging/META-INF/com/google/android/update-binary" << 'UB'
#!/sbin/sh
umask 022
OUTFD=$2
ZIPFILE=$3
ui_print() { echo -e "ui_print $1\nui_print" >> /proc/self/fd/$OUTFD; }
MODID=muyu_computer_use
MODPATH=/data/adb/modules/$MODID
mkdir -p "$MODPATH"
unzip -o "$ZIPFILE" -x 'META-INF/*' -d "$MODPATH" >&2
sh "$MODPATH/customize.sh"
UB
echo "#MAGISK" > "$BUILD/staging/META-INF/com/google/android/updater-script"
chmod 0755 "$BUILD/staging/META-INF/com/google/android/update-binary"

OUT_ZIP="$DIST/muyu-computer-use-${VER}.zip"
rm -f "$OUT_ZIP"
(cd "$BUILD/staging" && zip -qr "$OUT_ZIP" .)
echo "Built: $OUT_ZIP"
sha256sum "$OUT_ZIP"
