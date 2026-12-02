#!/system/bin/sh
pm uninstall com.muyu.audiorouter 2>/dev/null || true
rm -rf /data/adb/muyu_audio_router
