# PixelOS 17 Fixes & Improvements for Xiaomi Pad 7 Pro (`muyu`)

Unified repository containing all active, minimal, **reboot-verified** KernelSU / Zygisk improvements for **Xiaomi Pad 7 Pro (`muyu`, SM8635)** running **PixelOS 17 (`20261130+`, Android 17 / SDK 37)**.

> **Zero Vector / Zero LSPosed required!** All UI modules use pure **Zygisk API v4** (`arm64-v8a`), only load in their exact target system process (`com.android.settings` or `com.android.systemui`), and immediately `dlclose` in every other app (including GMS / Play Store / banking apps) for zero Play Integrity impact.
>
> Obsolete fixes already merged upstream into PixelOS 17 (`20261130+`) — such as custom `libbluetooth_jni.so` aptX Lossless binary patches, `audio_policy_configuration.xml` overrides, `Vendor_15d9_Product_00a3.idc/.kcm/.kl` overrides, and standalone `midevauthd`/`kbd_auth` replacements — have been removed to keep the system clean and conflict-free.

---

## Included Modules (Ready-to-Flash in [Releases](../../releases/latest))

| Module | Zip Asset | Requires Zygisk | Target Process | What It Does |
| :--- | :--- | :---: | :--- | :--- |
| **1. Keyboard MiAuth SELinux Fix** | `muyu-keyboard-auth-fix-v1.0.0.zip` | No | SELinux / `service.sh` | Fixes the magnetic keyboard dying after idle on PixelOS 17 (`20261130+`) by adding the missing SELinux binder rule (`xiaomi_kbd_auth` ↔ `hal_midevauth_default`) so `xiaomi-keyboard-auth` completes MiAuth STEP 5 (`MiAuth complete`), and stops `toucheventcheck` if still running. |
| **2. Bluetooth Codec Indicator & Switcher** | `muyu-bt-codec-ui-zygisk-v1.0.0.zip` | Yes (Pure Zygisk) | `com.android.settings` only | Displays live audio codec info directly on connected Bluetooth devices (e.g. `aptX Lossless (44.1 kHz / 24-bit)`, `aptX Adaptive`, `LDAC`, `LHDC V5`, `aptX HD`, `AAC`, `SBC`, `LE Audio (LC3)`) and adds an interactive **Audio Codec** switcher dialog inside Device Details — works with the ROM's built-in aptX Lossless stack without Vector/LSPosed. |
| **3. Adaptive Keyboard OSD Overlay** | `muyu-kbd-osd-zygisk-v1.0.0.zip` | Yes (Pure Zygisk) | `com.android.systemui` only | Material You adaptive Monet floating pill HUD when **Volume**, **Brightness**, or **Caps Lock** is pressed on the physical/magnetic keyboard. Cleanly suppresses and replaces stock Volume & Brightness dialogs for keyboard keys while keeping physical tablet side buttons untouched. |
| **4. Play Integrity STRONG Helper** *(Optional)* | `muyu-integrity-fix-v1.1.0.zip` | No | `post-fs-data` / `service.sh` | Reboot-persistent Play Integrity STRONG helper for Tricky Store + Play Integrity Fix: restores `ro.boot.vbmeta.digest` & Verified Boot props, fixes `custom_muyu` / `userdebug` leaks, persistently disables conflicting PixelOS `PropImitationHooks`, and keeps Tricky Store in Android 17 Leaf Hack mode (`osVersion=170000`). *(Does **NOT** include any private `keybox.xml` or personal boot hash.)* |

---

## Adaptive Keyboard OSD Preview (`muyu-kbd-osd`)

Automatically adapts to your system's **Material You / Monet dynamic accent palette** and **Dark / Light mode** in real time:

| Volume HUD (Replaces Stock VolumeDialog) | Brightness HUD (Replaces Stock BrightnessDialog) |
| :---: | :---: |
| ![Volume HUD](assets/osd_volume_rose.png) | ![Brightness HUD](assets/osd_brightness_rose.png) |

| Caps Lock ON | Caps Lock OFF |
| :---: | :---: |
| ![Caps Lock ON](assets/osd_caps_on_rose.png) | ![Caps Lock OFF](assets/osd_caps_off_rose.png) |

---

## Installation
1. Download the `.zip` modules you need from **[Releases](../../releases/latest)**.
2. Flash them in **KernelSU / KernelSU-Next** (or Magisk) with **Zygisk Next** (or ReZygisk / Magisk Zygisk) enabled for the pure-Zygisk UI modules.
3. **Reboot** the tablet.

### Verification Checklist
- **Keyboard MiAuth:** `dmesg | grep xiaomi_kbd_auth` returns `0` AVC denials; `logcat -d -s xiaomi-keyboard-auth:I` shows `MiAuth complete`.
- **Bluetooth Codec UI:** Open **Settings → Connected devices** → live codec badge appears on connected audio devices; tap ⚙️ → tap **Audio Codec** to switch codecs seamlessly.
- **Keyboard OSD:** Press **Volume**, **Brightness**, or **Caps Lock** on the Xiaomi Magnetic Keyboard → adaptive Monet floating pill appears with zero stock dialog overlap.
- **Process Isolation:** `grep muyu_ /proc/$(pidof com.google.android.gms.unstable)/maps` returns nothing (completely unloaded outside `Settings` / `SystemUI`).

---

## Building From Source (On-Device in Termux or Linux)
Requires `clang++` (Android arm64 target), `javac`, `d8`, `android.jar`, and `python3`:
```bash
chmod +x scripts/build_all.sh
./scripts/build_all.sh
```
All flashable zips and `SHA256SUMS.txt` are generated in `dist/`.
