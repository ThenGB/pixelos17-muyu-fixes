#!/system/bin/sh
pkill -f "[M]uyuComputerUseD" 2>/dev/null || true
rm -f /data/adb/ksu/bin/muyu-cu /data/local/tmp/muyu_computer_used.jar /data/local/tmp/muyu_computer_use.log /data/local/tmp/muyu_cu_sup.pid /data/local/tmp/muyu_cu_screen.* /data/local/tmp/MuyuComputerUse.apk /data/local/tmp/muyu_computer_use_apk.sha256
