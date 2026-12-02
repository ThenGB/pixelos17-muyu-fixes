# PixelOS 17 Fixes & Improvements for Xiaomi Pad 7 Pro (`muyu`)

Unified repository containing all active, minimal, **reboot-verified** KernelSU / Zygisk improvements for **Xiaomi Pad 7 Pro (`muyu`, SM8635)** running **PixelOS 17 (`20261130+`, Android 17 / SDK 37)**.

> **Zero Vector / Zero LSPosed required!** All UI modules use pure **Zygisk API v4** (`arm64-v8a`) or a clean root `app_process` service — zero injection into GMS / Play Store / banking apps, zero Play Integrity impact.

---

## Included Modules (Ready-to-Flash in [Releases](../../releases/latest))

| Module | Zip Asset | Requires Zygisk | What It Does |
| :--- | :--- | :---: | :--- |
| **1. Audio Device Router, Per-App Volume & Multi-Audio Focus** *(v2.0.0)* | `muyu-audio-router-v2.0.0.zip` | Optional (for Settings Sound integration) | Windows-style **Speaker/Output & Microphone Device Selector**, **Live Per-App Volume & Mute** (`AudioPlaybackCallback` + `PlayerProxy` `VolumeShaper`), **Multi Audio Focus** toggle (`AudioManager.setMultiAudioFocusEnabled` — play 2+ apps simultaneously without pausing each other), **Simultaneous Per-App Output Device Routing** (`Dynamic AudioPolicy` + `ROUTE_FLAG_RENDER` + `RULE_MATCH_UID` so two apps can play on e.g. Bluetooth & Built-in Speaker at the same time!), **Android Settings → Sound & vibration integration** (native Material 3 Expressive `SliderPreference`s + Multi Audio Focus switch), Bluetooth A2DP Codec / Sample Rate / Format controls, and a complete **Windows-Style Mic Test Studio**. |
| **2. Interactive Adaptive Keyboard OSD + App Volume Mixer** *(v2.0.0)* | `muyu-kbd-osd-zygisk-v2.0.0.zip` | Yes (Pure Zygisk) | Material You adaptive Monet floating HUD for physical/magnetic keyboard **Volume**, **Brightness**, and **Caps Lock** keys. Features **touch scrubbing**, **tap Speaker icon to Mute/Unmute**, authoritative kernel `EV_LED` Caps Lock sync, plus an expandable **Per-App Volume, Per-App Output Switcher & Multi Audio Focus** mixer that works seamlessly in **both the Keyboard OSD and alongside the normal SystemUI Volume Dialog**. Only loads in `com.android.systemui`. |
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
4. Control **Per-App Volume**, **Multi Audio Focus**, and **Simultaneous Per-App Output Devices** from **any of the 3 synced entry points**:
   - **Audio Router** app (App Drawer)
   - **Android Settings → Sound & vibration → Per-App Volume & Multi-Audio**
   - **Keyboard Volume OSD** (`Mixer` chip) or **Normal System Volume Panel** (`App Volume` floating pill)
