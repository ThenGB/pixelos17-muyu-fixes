# PixelOS 17 Fixes & Improvements for Xiaomi Pad 7 Pro (`muyu`)

Unified repository containing all active, minimal, **reboot-verified** KernelSU / Zygisk improvements for **Xiaomi Pad 7 Pro (`muyu`, SM8635)** running **PixelOS 17 (`20261130+`, Android 17 / SDK 37)**.

> **Zero Vector / Zero LSPosed required!** All UI modules use pure **Zygisk API v4** (`arm64-v8a`) or a clean root `app_process` service — zero injection into GMS / Play Store / banking apps, zero Play Integrity impact.

---

## Included Modules (Ready-to-Flash in [Releases](../../releases/latest))

| Module | Zip Asset | Requires Zygisk | What It Does |
| :--- | :--- | :---: | :--- |
| **1. Audio Device Router, True Bit-Perfect, Per-App Volume & Low-Latency Sync** *(v2.9.0)* | `muyu-audio-router-v2.9.0.zip` | Recommended (Zygisk WCN785x BT ULL/LL + Settings Sound) | **Zero-Fork Idle & True Multi-Rate Adaptive Bit-Perfect + Dolby Atmos Engine** — bounded 6-thread HTTP pool & zero-churn single-executor playing-only status-bar notification service, instant BT/USB disconnect state cleanup + immediate adaptive re-sync, in-process `ActivityManager` foreground focus detection & screen-state-aware sleep (`2500 ms` screen-OFF / `1200 ms` idle / `550 ms` playing, **`1.8–2.8 ms`** `/telemetry`, 5× lower idle WCN785x BT wakeups), multi-line `mCodecsSelectableCapabilities` parser for live 1:1 switching across **all** native rates (`44.1 kHz` aptX Lossless ↔ `48 kHz` / `96 kHz` aptX Adaptive, LDAC, LHDCv5, `60 ms` debounce), accurate Android 17 AudioFlinger + BT Delay Reporting `latencyMs`, real-time AudioFlinger Effect Chain detection for **Dolby Atmos (`DAP_offload`)** / EQ (Tier-2 1:1 zero-resample on USB DAC when ON, Tier-1 384 kHz bypass when OFF), **Native Android Settings → Sound & vibration integration** (2-way **Multi Audio Focus** & **Auto True Bit-Perfect** toggles, live pipeline + Dolby status, and **Thick Pill Sliders** inside the Settings Mixer dialog), **LE Audio (LC3)**, **High-Craft Thick Pill Sliders (`ThickPillSlider`)** everywhere, **Simultaneous Multi-Device Output**, and **Mic Test Studio**. |
| **2. Interactive Adaptive Keyboard OSD + Side Mixer & Dockable Audio Sidebar** *(v2.10.0)* | `muyu-kbd-osd-zygisk-v2.10.0.zip` | Yes (Pure Zygisk) | **Fixed First-Press Caps Lock Hardware Sync** (`/sys/class/leds/*capslock*/brightness` + `EVIOCGLED` polling in ~10 ms), **Upgraded 144Hz Spring-Physics Expressive OSD Animations**, **High-Craft Thick Pill Sliders (`ThickPillSliderView`) Everywhere**, **Sculpted Frosted-Glass Minimized Edge Handle (`EdgeHandleView`)** with glowing emerald/Monet light-bar, luminous active Bit-Perfect micro-dot, crisp micro `kHz/BP` readout & lightweight `GET /telemetry` closed-state polling, **Zero-Churn Diff-Rendered Expanded Audio Sidebar** with **Inline 1-Tap Output Device Switcher** (tap active device name `▾` to switch Speaker / BT / USB DAC / LE Audio right inside the sidebar!), live-synced **Output Volume** + **Per-App Now-Playing Volume** thick sliders + 1-Tap **Dolby Atmos ↗** pill, and **Settled Multi-Rate `BtLowLatencyBridge`** (`+650 ms` / `+1800 ms` post-connect capability syncs + `<2 ms` `/bt/events` push even when screen is OFF/locked). Only loads in `com.android.systemui`. |
| **3. Native Epson L120 / L121 Printer Driver & Maintenance Suite** *(v1.0.6)* | `muyu_epson_l121-v1.0.6.zip` | No | Full native Android **`PrintService`** (`Epson L120 / L121 Native USB`) over USB-C OTG — print directly from Chrome, Xodo, Docs, PDF Viewer, Gallery, Gmail, or Office with **zero third-party apps (no NokoPrint)**. Implements hardware-exact **ESC/P2 2000 4-color CMYK variable-drop streaming ring-buffer raster** calibrated for **Epson L120/L121 (`FA04000` 3 pL VSDT) + Epson 664 dye ink** (`physical_xdpi=360` with 2-pass `720 DPI` & 4-pass `1440 DPI` horizontal micro-interlacing, **True Constant-Advance Prime Staggered MicroWeave** (`step=59` color / `179` mono, zero periodic block seams), **Unidirectional precision (`ESC U 1`) + smooth carriage (`ESC(s) 2`)** at Photo 720×720 & Best Photo 1440×720, native `model_80` droplet codes (`0x10 / 0x11 / 0x12`), `ESC(D)=(14400,80,40)`, `ESC(U)` `unit_scale=2880`, `<MinNozzles>60</MinNozzles>` padding, `<sendZeroAdvance/>`, `REMOTE1`-preserving page init, hardware-bracketed **Epson 664 dye HSL 3D color LUT** (`17×17×17` trilinear), balanced dot-gain tone curve, pure-K crisp black text + smooth `t^1.5` GCR, Total Ink Limit per paper type, serpentine Floyd-Steinberg halftoning, user **Ink Density** slider `-40%..+40%`, < 9 MB raster RAM up to 1440×720 Best Photo, seekable spooling for Android PrintSpooler pipe FDs, automatic 90° CW landscape rotation, main-thread-safe `PrintJob` dispatching, and interactive USB permission handoff), all paper sizes (A4, Letter, Legal, **F4/Folio**, A5, A6, B5, 4×6", 5×7", Envelopes), Media Types (`FeedSequence`), 360–1440 DPI quality presets, Quiet Mode, High Speed Bidirectional, Borderless, Mirror Image, Color Correction, and the **complete Epson L120/L121 Hardware Maintenance Suite (`ESC ( R REMOTE1`)**: **Nozzle Check**, **Head Cleaning** (Standard/Black/Color/Deep), **Power Ink Flushing**, **4-Pass Print Head Alignment Wizard + EEPROM Save (`DT`/`DA`/`SV`)**, **CMYK + Skin/Sky + 10–100% Grayscale Driver Test Page**, **Paper Eject**, **USB Soft Reset**, **EcoTank Monitor**, and **Direct PDF/Photo Print**. |
| **4. Bluetooth Codec Indicator & Switcher** *(v1.1.0)* | `muyu-bt-codec-ui-zygisk-v1.1.0.zip` | Yes (Pure Zygisk) | Displays live audio codec info directly on connected Bluetooth devices in Settings (**`aptX Lossless`**, **`aptX Adaptive ULL`**, **`aptX Adaptive LL`**, `aptX Adaptive`, `LDAC`, `LHDC V5`, `aptX HD`, `AAC`, `SBC`, `LE Audio (LC3)`), adds an interactive **Audio Codec** switcher dialog (including one-tap **`aptX Adaptive ULL (48 kHz / Low Latency)`**) in Device Details, and uses smart Bluetooth-page-aware low-CPU polling. Only loads in `com.android.settings`. |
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
