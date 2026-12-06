#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
VER=$(grep '^version=' module.prop | cut -d= -f2)
OUT="muyu-wfd-fix-${VER}.zip"
rm -f "$OUT" SHA256SUMS.txt
python3 - "$OUT" <<'PY'
import os, sys, zipfile
out = sys.argv[1]
exclude = {out, "SHA256SUMS.txt", "build.sh", ".git"}
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for root, dirs, files in os.walk("."):
        dirs[:] = sorted(d for d in dirs if d not in exclude)
        for f in sorted(files):
            if f in exclude or f.endswith(".zip"):
                continue
            full = os.path.join(root, f)
            arc = os.path.relpath(full, ".")
            info = zipfile.ZipInfo(arc)
            st = os.stat(full)
            info.external_attr = (st.st_mode & 0xFFFF) << 16
            with open(full, "rb") as fp:
                z.writestr(info, fp.read(), zipfile.ZIP_DEFLATED)
print(f"Built {out} ({os.path.getsize(out)} bytes)")
PY
sha256sum "$OUT" > SHA256SUMS.txt
cat SHA256SUMS.txt
