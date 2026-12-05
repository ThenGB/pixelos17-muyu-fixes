# PixelOS 17 Fixes & Improvements for Xiaomi Pad 7 Pro (`muyu`)

Unified repository containing all active, minimal, **reboot-verified** KernelSU / Zygisk improvements for **Xiaomi Pad 7 Pro (`muyu`, SM8635)** running **PixelOS 17 (`20261130+`, Android 17 / SDK 37)**.

> **Zero Vector / Zero LSPosed required!** All UI modules use pure **Zygisk API v4** (`arm64-v8a`) or a clean root `app_process` service — zero injection into GMS / Play Store / banking apps, zero Play Integrity impact.

---

## Included Modules (Ready-to-Flash in [Releases](../../releases/latest))

| Module | Zip Asset | Requires Zygisk | What It Does |
| :--- | :--- | :---: | :--- |
| **1. Audio Device Router, Per-App Volume, Multi-Audio & Low-Latency Sync** *(v2.3.1)* | `muyu-audio-router-v2.3.1.zip` | Recommended (Zygisk WCN785x BT ULL/LL + Settings Sound) | Windows-style **Speaker/Output & Microphone Device Selector**, **Playing-Only Per-App Volume & Mute** (`AudioPlaybackCallback` + `PlayerProxy` `VolumeShaper`), **Multi Audio Focus** toggle, **Simultaneous Multi-Device Output & Per-Device Volume** (`Dynamic AudioPolicy` `ROUTE_FLAG_RENDER` + `RULE_MATCH_UID`), **Live Hardware-Verified 4-Layer Zero-Quality-Loss Bluetooth Game Low-Latency Engine**: **(1)** Native Zygisk **`com.android.bluetooth` QTI WCN785x HCI Engine** (`MuyuBtLL`) that intercepts `BTM_VendorSpecificCommand` (`0xFC0A` via writable `.data` pointer + version-resilient ARM64 scanner) to replace PixelOS 17's hardcoded `ttp=150 ms` with **`45 ms` (ULL) / `60 ms` (LL)** and hardcoded `0x1000` HQ mode with **`0x4000` (`ULTRA_LOW_LATENCY`) / `0x2000` (`LOW_LATENCY`)**, plus **live zero-glitch dynamic switching** (`sub 0x13`); **(2)** Fixed `codec_specific_1` (`0x4000`/`0x2000` at full **48 kHz / 24-bit** studio depth) + `48 kHz` same-rate reconfigure nudge so Qualcomm ADSP (`aptx_adaptive_enc_module.so.1`) & WCN785x stay 100% synchronized; **(3)** Post-reconfigure `FastMixer` keeper bounce so `BTA_AvSetLatency` / `L2CA_UseLatencyMode` stays **`is_low_latency: true`** after `OnSessionStarted`; **(4)** `GameManagerService` + fast 750ms foreground rhythm-game detection (*BanG Dream! Our Notes*, *Bandori*, *Project Sekai*, *Arcaea*, *Phigros*, *D4DJ*, *Cytus*, *Deemo*, *osu!*, etc.) with auto-restore to **`aptX Lossless` (44.1 kHz / 24-bit)** on game exit; plus **Live Sample Rate / Codec / Bit-Perfect Telemetry** (zero `getSupportedMixerAttributes` spam), **Settings → Sound & vibration integration**, and **Mic Test Studio**. |
| **2. Interactive Adaptive Keyboard OSD + Non-Interruptive Side Mixer & Audio Sidebar** *(v2.4.2)* | `muyu-kbd-osd-zygisk-v2.4.2.zip` | Yes (Pure Zygisk) | **144Hz GPU-accelerated spring-physics** Material You HUD for physical/magnetic keyboard **Volume**, **Brightness**, and **Caps Lock** keys, **True Unified SystemUI VolumeDialog + Side-Attached Expandable Per-App Mixer** (directly binds PixelOS 17's live `VolumeDialog` `DecorView` attach lifecycle & `VolumeDialogVisibilityInteractor.resetDismissTimeout()` / `dismissDialog()` with a 1000ms keep-alive heartbeat while expanded/dragging, bidirectional `ACTION_OUTSIDE` handling so touching our bar keeps the stock volume slider open while tapping outside closes BOTH simultaneously, and real-time Master SeekBar sync with interactive **Dropdown/Popup Output Device Picker**), a **Proper Draggable Edge Show/Hide Handle + Full-Detail Collapsible Side Audio Sidebar** (with 1-tap `Boost BT ULL` and `Multi-Audio` controls), and the fixed **`BLUETOOTH_PRIVILEGED` A2DP Game ULL/LL Bridge** (exact `CODEC_ID_APTX_ADAPTIVE = 0x00ad00d7ffL`, selectable `BluetoothCodecType` lookup, `0x4000` ULL / `0x2000` LL tier sync, `48 kHz` same-rate nudge, post-`CODEC_CONFIG_CHANGED` `setLowLatencyAudioAllowed(true)` re-assertion at `+550ms` & `+1350ms`, and LDAC 96→48 kHz game optimization). Only loads in `com.android.systemui`. |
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
