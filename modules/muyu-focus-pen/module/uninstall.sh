#!/system/bin/sh
echo 1 > /sys/class/qcom-battery/wireless_boost_en 2>/dev/null || true
echo 1 > /sys/class/qcom-battery/reverse_chg_mode 2>/dev/null || true
am startservice -n org.lineageos.pen/.PenService --ez refresh_probe true >/dev/null 2>&1 || true
cmd appops set org.lineageos.pen POST_NOTIFICATION allow 2>/dev/null || true
pm uninstall com.muyu.focuspen >/dev/null 2>&1 || true
rm -rf /data/adb/muyu_focus_pen
