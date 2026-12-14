#!/system/bin/sh
echo "=== Muyu HyperFrames Action ==="
echo "Checking & applying upstream updates from heygen-com/hyperframes..."
/system/bin/hyperframes-update --check --apply
echo ""
echo "Installed status:"
cat /data/adb/hyperframes/state/installed.json 2>/dev/null || echo "(not yet installed)"
