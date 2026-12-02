# PixelOS 17 Fixes & Improvements for Xiaomi Pad 7 Pro (`muyu`)

Unified repository containing all active, minimal, **reboot-verified** KernelSU / Zygisk improvements for **Xiaomi Pad 7 Pro (`muyu`, SM8635)** running **PixelOS 17 (`20261130+`, Android 17 / SDK 37)**.

> **Zero Vector / Zero LSPosed required!** All UI modules use pure **Zygisk API v4** (`arm64-v8a`) or a clean root `app_process` service — zero injection into GMS / Play Store / banking apps, zero Play Integrity impact.

---

## Included Modules (Ready-to-Flash in [Releases](../../releases/latest))

| Module | Zip Asset | Requires Zygisk | What It Does |
| :--- | :--- | :---: | :--- |
| **1. Audio Device Router, Per-App Volume, Multi-Audio & Low-Latency Sync** *(v2.1.1)* | `muyu-audio-router-v2.1.1.zip` | Optional (for Settings Sound integration) | Windows-style **Speaker/Output & Microphone Device Selector**, **Playing-Only Per-App Volume & Mute** (`AudioPlaybackCallback` + `PlayerProxy` `VolumeShaper`), **Multi Audio Focus** toggle, **Simultaneous Multi-Device Output & Per-Device Volume** (`Dynamic AudioPolicy` `ROUTE_FLAG_RENDER` + `RULE_MATCH_UID`), **Zero-Quality-Loss Low-Latency Game & Audio Sync** (`audio.deep_buffer.media=false` FastMixer 4 ms + Qualcomm PAL `game_mode=true` + `BluetoothDevice.setLowLatencyAudioAllowed(true)` + automatic `aptX Adaptive 48 kHz/24-bit LL` during games with auto-restore to `aptX Lossless`), **Live Status Bar Sample Rate Icon + Active Codec (`aptX Lossless` / `LDAC` / `LHDC V5` / `AAC` / `USB PCM`) + Explicit Bit-Perfect `ON`/`OFF` Telemetry** (silent `IMPORTANCE_DEFAULT` status-bar badge + `dumpsys bluetooth_manager` live codec resolver + post-unlock auto-start), **Android Settings → Sound & vibration Material 3 Expressive integration**, and a complete **Windows-Style Mic Test Studio**. |
| **2. Interactive Adaptive Keyboard OSD + Multi-Device & Per-App Mixer** *(v2.1.1)* | `muyu-kbd-osd-zygisk-v2.1.1.zip` | Yes (Pure Zygisk) | Material You adaptive Monet floating HUD for physical/magnetic keyboard **Volume**, **Brightness**, and **Caps Lock** keys, plus a sleek **Live Status Bar Audio Pill** (`● 44.1kHz · aptX Lossless · BP OFF` / `BP ON`) that automatically appears while audio is playing and detaches cleanly when idle. Displays the **actual active playback device name**, adds an independent **secondary device volume slider** when 2+ output devices play simultaneously (keyboard controls primary, touch adjusts secondary), preserves the main volume slider when expanding **playing-only Per-App Volume & Output** controls, and integrates seamlessly alongside the normal SystemUI Volume Dialog. Only loads in `com.android.systemui`. |
| **3. Bluetooth Codec Indicator & Switcher** | `muyu-bt-codec-ui-zygisk-v1.0.0.zip` | Yes (Pure Zygisk) | Displays live audio codec info directly on connected Bluetooth devices in Settings (`aptX Lossless (44.1 kHz / 24-bit)`, `aptX Adaptive`, `LDAC`, `LHDC V5`, `aptX HD`, `AAC`, `SBC`, `LE Audio (LC3)`) and adds an interactive **Audio Codec** switcher dialog in Device Details. Only loads in `com.android.settings`. |
| **4. Keyboard MiAuth SELinux Fix** | `muyu-keyboard-auth-fix-v1.0.0.zip` | No | Fixes the magnetic keyboard dying after idle on PixelOS 17 (`20261130+`) by adding the missing SELinux binder rule (`xiaomi_kbd_auth` ↔ `hal_midevauth_default`) for MiAuth STEP 5, and stops `toucheventcheck` if still running. |
| **5. Play Integrity STRONG Helper** *(Optional)* | `muyu-integrity-fix-v1.1.0.zip` | No | Reboot-persistent Play Integrity STRONG helper for Tricky Store + Play Integrity Fix (bring your own `keybox.xml`; ZERO private keys or personal hashes included). |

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
