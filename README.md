# PixelOS 17 Fixes & Improvements for Xiaomi Pad 7 Pro (`muyu`)

Unified repository containing all active, minimal, **reboot-verified** KernelSU / Zygisk improvements for **Xiaomi Pad 7 Pro (`muyu`, SM8635)** running **PixelOS 17 (`20261130+`, Android 17 / SDK 37)**.

> **Zero Vector / Zero LSPosed required!** All UI modules use pure **Zygisk API v4** (`arm64-v8a`) or a clean root `app_process` service — zero injection into GMS / Play Store / banking apps, zero Play Integrity impact.

---

## Included Modules (Ready-to-Flash in [Releases](../../releases/latest))

| Module | Zip Asset | Requires Zygisk | What It Does |
| :--- | :--- | :---: | :--- |
| **1. Audio Device Router, True Bit-Perfect, Per-App Volume & Low-Latency Sync** *(v2.4.4)* | `muyu-audio-router-v2.4.4.zip` | Recommended (Zygisk WCN785x BT ULL/LL + Settings Sound) | **Instant Event-Driven Universal Adaptive True Bit-Perfect Engine** (`55–93 ms` track detection, real-time `<2 ms` HTTP long-poll `/bt/events` push working even with screen OFF/locked, lock-free atomic AudioFlinger map swap, featherweight `3.9 ms` `/telemetry` endpoint) across **ALL outputs** — **USB-C DACs** (official single-mixPort `usbv2_audio_policy_configuration.xml` exposing real **`AUDIO_OUTPUT_FLAG_BIT_PERFECT`** bypass + `ro.vendor.audio.usb.max_sample_rate=384000` up to **384 kHz**, instant same-app track-switch re-detection with `120 ms` cooldown + auto-retry, falling back to highest DAC rate when track > DAC max), **Bluetooth A2DP** (multi-rate `44.1–192 kHz` policy overlay + real `mCodecsSelectableCapabilities` matching across `aptX Lossless`, `aptX Adaptive`, `LDAC`, `LHDCv5`, ultra-snappy `110 ms` debounce + single-executor `VolumeShaper` `55ms/130ms` smooth micro-fade transition, yielding instantly to Game ULL when gaming), **Bluetooth LE Audio (LC3)** (`AUDIO_DEVICE_OUT_BLE_HEADSET`, `BLE_SPEAKER`, `BLE_BROADCAST` & `AUDIO_DEVICE_IN_BLE_HEADSET` `AUDIO_FORMAT_LC3` in `sku_cliffs/audio_policy_configuration.xml` via Qualcomm PAL hardware offload), **Wired Headphones** (`44.1–192 kHz` multi-rate), and **Built-in Speaker** (`48 kHz` 16/24/32-bit 1:1 native / max HW rate), **Playing-Only Status Bar Rate/BP Notification** (`750 ms` lightweight `/telemetry` poll, zero idle notification), Windows-style **Speaker/Output & Microphone Device Selector**, **Playing-Only Per-App Volume & Mute**, **Multi Audio Focus**, **Simultaneous Multi-Device Output**, **4-Layer Zero-Quality-Loss BT Game Low-Latency Engine**, **Settings → Sound & vibration integration**, and **Mic Test Studio**. |
| **2. Interactive Adaptive Keyboard OSD + Side Mixer & Dockable Audio Sidebar** *(v2.5.3)* | `muyu-kbd-osd-zygisk-v2.5.3.zip` | Yes (Pure Zygisk) | **144Hz GPU-accelerated spring-physics** Material You HUD for physical/magnetic keyboard **Volume**, **Brightness**, and **Caps Lock** keys, **True Unified SystemUI VolumeDialog + Side-Attached Expandable Per-App Mixer**, **Sleek Refined 2D-Draggable Left/Right Dockable Audio Sidebar** (`278dp` frosted glass card, slimmer `24dp` edge handle with `setSystemGestureExclusionRects`, anchored directly at the handle's exact edge & Y coordinate, minimal icon header `⇄` / `✕` / `◂`, hero rate card + playing-only `♫ Source → Output` signal chain strip, compact single-row 3-pill quick controls `Auto BP` / `Game ULL` / `Multi`), and the **Instant Event-Driven `BLUETOOTH_PRIVILEGED` A2DP Adaptive Bit-Perfect & Game ULL/LL Bridge** (dedicated `MuyuBtEventPush` long-poll receiver waking in `<2 ms` even when screen is OFF/locked, automatic cooldown retry so rapid track switches are never dropped, zero double-reconfigure/`curSpec3` loop dropouts, crisp `55ms/130ms` smooth micro-fade). Only loads in `com.android.systemui`. |
| **3. Native Epson L120 / L121 Printer Driver & Maintenance Suite** *(v1.0.6)* | `muyu_epson_l121-v1.0.6.zip` | No | Full native Android **`PrintService`** (`Epson L120 / L121 Native USB`) over USB-C OTG — print directly from Chrome, Xodo, Docs, PDF Viewer, Gallery, Gmail, or Office with **zero third-party apps (no NokoPrint)**. Implements hardware-exact **ESC/P2 2000 4-color CMYK variable-drop streaming ring-buffer raster** calibrated for **Epson L120/L121 (`FA04000` 3 pL VSDT) + Epson 664 dye ink** (`physical_xdpi=360` with 2-pass `720 DPI` & 4-pass `1440 DPI` horizontal micro-interlacing, **True Constant-Advance Prime Staggered MicroWeave** (`step=59` color / `179` mono, zero periodic block seams), **Unidirectional precision (`ESC U 1`) + smooth carriage (`ESC(s) 2`)** at Photo 720×720 & Best Photo 1440×720, native `model_80` droplet codes (`0x10 / 0x11 / 0x12`), `ESC(D)=(14400,80,40)`, `ESC(U)` `unit_scale=2880`, `<MinNozzles>60</MinNozzles>` padding, `<sendZeroAdvance/>`, `REMOTE1`-preserving page init, hardware-bracketed **Epson 664 dye HSL 3D color LUT** (`17×17×17` trilinear), balanced dot-gain tone curve, pure-K crisp black text + smooth `t^1.5` GCR, Total Ink Limit per paper type, serpentine Floyd-Steinberg halftoning, user **Ink Density** slider `-40%..+40%`, < 9 MB raster RAM up to 1440×720 Best Photo, seekable spooling for Android PrintSpooler pipe FDs, automatic 90° CW landscape rotation, main-thread-safe `PrintJob` dispatching, and interactive USB permission handoff), all paper sizes (A4, Letter, Legal, **F4/Folio**, A5, A6, B5, 4×6", 5×7", Envelopes), Media Types (`FeedSequence`), 360–1440 DPI quality presets, Quiet Mode, High Speed Bidirectional, Borderless, Mirror Image, Color Correction, and the **complete Epson L120/L121 Hardware Maintenance Suite (`ESC ( R REMOTE1`)**: **Nozzle Check**, **Head Cleaning** (Standard/Black/Color/Deep), **Power Ink Flushing**, **4-Pass Print Head Alignment Wizard + EEPROM Save (`DT`/`DA`/`SV`)**, **CMYK + Skin/Sky + 10–100% Grayscale Driver Test Page**, **Paper Eject**, **USB Soft Reset**, **EcoTank Monitor**, and **Direct PDF/Photo Print**. |
| **4. Bluetooth Codec Indicator & Switcher** | `muyu-bt-codec-ui-zygisk-v1.0.0.zip` | Yes (Pure Zygisk) | Displays live audio codec info directly on connected Bluetooth devices in Settings (`aptX Lossless (44.1 kHz / 24-bit)`, `aptX Adaptive`, `LDAC`, `LHDC V5`, `aptX HD`, `AAC`, `SBC`, `LE Audio (LC3)`) and adds an interactive **Audio Codec** switcher dialog in Device Details. Only loads in `com.android.settings`. |
| **5. Keyboard MiAuth SELinux Fix** | `muyu-keyboard-auth-fix-v1.0.0.zip` | No | Fixes the magnetic keyboard dying after idle on PixelOS 17 (`20261130+`) by adding the missing SELinux binder rule (`xiaomi_kbd_auth` ↔ `hal_midevauth_default`) for MiAuth STEP 5, and stops `toucheventcheck` if still running. |
| **6. Play Integrity STRONG Helper** *(Optional)* | `muyu-integrity-fix-v1.1.0.zip` | No | Reboot-persistent Play Integrity STRONG helper for Tricky Store + Play Integrity Fix (bring your own `keybox.xml`; ZERO private keys or personal hashes included). |

---

## Previews

### Audio Device Router, Per-App Volume & Mic Studio (`muyu-audio-router`)
| Output & Format Control | Input & Live Mic Test Studio | Per-App Audio Profiles |
| :---: | :---: | :---: |
| ![Output & Format](assets/audio_router_output.png) | ![Mic Test Studio](assets/audio_router_mic_test.png) | ![Per-App Profiles](assets/audio_router_perapp.png) |

### Interactive Adaptive Keyboard OSD (`muyu-kbd-osd`)
| Volume HUD (Touch-Scrubbable) | Brightness HUD (Touch-Scrubbable) | Caps Lock ON / OFF (`EV_LED` Synced) |
| :---: | :---: | :---: |
| ![Volume HUD](assets/osd_volume_rose.png) | ![Brightness HUD](assets/osd_brightness_rose.png) | ![Caps Lock ON](assets/osd_caps_on_rose.png) |

---

## Installation
1. Download the `.zip` modules you want from **[Releases](../../releases/latest)**.
2. Flash them in **KernelSU / KernelSU-Next** (or Magisk) with **Zygisk Next** (or ReZygisk / Magisk Zygisk) enabled for the pure-Zygisk modules.
3. **Reboot** the tablet.
4. Control **Per-App Volume**, **Multi Audio Focus**, **Multi-Device Volume**, **Low-Latency Game Sync**, and **Live Bit-Perfect / Sample Rate Telemetry** from:
   - **Audio Router** app (App Drawer)
   - **Android Settings → Sound & vibration → Per-App Volume & Multi-Audio**
   - **Keyboard Volume OSD** or **Normal System Volume Panel**
