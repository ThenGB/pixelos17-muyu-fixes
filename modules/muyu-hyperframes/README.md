# Muyu HyperFrames Engine (`muyu-hyperframes`)

KernelSU / Magisk module porting **HeyGen HyperFrames** (`heygen-com/hyperframes`) natively to **Xiaomi Pad 7 Pro (`muyu`, arm64-v8a)** with automatic GitHub release/commit self-updating.

## Features
- **Automatic GitHub Self-Updater (`hyperframes-update`)**: Polls `https://api.github.com/repos/heygen-com/hyperframes/releases/latest` every 6 hours (configurable in `/data/adb/hyperframes/config.env`) and updates cleanly with rollback safety. Supports both `--mode=npm` (fast) and `--mode=source` (native ARM64 `pnpm build`).
- **KernelSU Manager Action Button (`action.sh`)**: Tap **Action** in KernelSU Manager to check & apply upstream HyperFrames updates on demand.
- **Android / `muyu` Runtime Bridge (`hyperframes`)**: Auto-detects Node.js >= 22.19 (Termux or standalone ARM64), FFmpeg, and headless Chromium; isolates `TMPDIR` to `/data/adb/hyperframes/tmp` and unsets `WAYLAND_DISPLAY` for stable headless frame capture.
- **Gallery-Integrated Rendering (`hyperframes-render`)**: Runs `hyperframes lint` + `hyperframes render --workers 2` tuned for Snapdragon 8s Gen 3 and triggers Android `MEDIA_SCANNER_SCAN_FILE`.
- **Drop-Folder Auto-Render Queue**: Drop any HyperFrames project folder (containing `index.html`) into `/sdcard/HyperFrames/queue/` and the service renders it automatically into `/sdcard/HyperFrames/renders/`.

## Build
```bash
cd modules/muyu-hyperframes
./build.sh
```

## Usage on Xiaomi Pad 7 Pro
```bash
su -c "hyperframes-update --apply"
su -c "hyperframes-render /sdcard/HyperFrames/projects/bina-iman-skk-2026"
```
