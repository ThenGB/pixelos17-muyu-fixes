"""Replace the open-source module files in a pinned vendor payload."""

import shutil
import sys
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


def pack(base, source, build, output):
    files = {
        path.name: path for path in source.iterdir()
        if path.is_file() and (path.suffix in {".prop", ".sh", ".rule"})
    }
    for folder in ("system", "files"):
        for path in (source / folder).rglob("*"):
            if path.is_file():
                files[path.relative_to(source).as_posix()] = path
    files["zygisk/arm64-v8a.so"] = build / "zygisk/arm64-v8a.so"
    if source.name == "muyu-wps-pc":
        files["bin/muyu_mslgd"] = build / "bin/muyu_mslgd"

    temporary = output.with_suffix(".incomplete")
    try:
        with ZipFile(base) as vendor, ZipFile(temporary, "w") as module:
            for entry in vendor.infolist():
                if entry.filename in files or entry.is_dir():
                    continue
                with vendor.open(entry) as src, module.open(entry, "w") as dest:
                    shutil.copyfileobj(src, dest, length=1024 * 1024)
            for name, path in sorted(files.items()):
                entry = ZipInfo(name)
                mode = 0o755 if name.endswith(".sh") or name.startswith("bin/") else 0o644
                entry.external_attr = (0o100000 | mode) << 16
                entry.compress_type = ZIP_DEFLATED
                module.writestr(entry, path.read_bytes())
        temporary.replace(output)
    finally:
        temporary.unlink(missing_ok=True)


if __name__ == "__main__":
    pack(*(Path(argument) for argument in sys.argv[1:]))
