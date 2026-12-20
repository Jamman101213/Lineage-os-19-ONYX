#!/usr/bin/env python3
"""Pack boot, system and vendor images into a TWRP-flashable zip.

Usage:
  python tools/make-zip.py BOOT.img SYSTEM.img VENDOR.img OUT.zip

The system image is stored as 1 GiB parts (system.img.00, .01, ...) so
every entry stays under 2 GiB and the zip needs no ZIP64, which older
recovery unzip tools can't read. The installer is
zip/META-INF/com/google/android/update-binary from this repo.

sha256sums.txt holds "<sha256>  <name>  <bytes>  <dd bs>  <dd count>" for
boot.img, vendor.img and the whole system.img; the installer checks each
partition with it. bs/count are precomputed because TWRP's shell does
32-bit arithmetic.
"""
import hashlib
import os
import sys
import zipfile

CHUNK = 1024 * 1024 * 1024          # 1 GiB per system part
BUF = 8 * 1024 * 1024
HERE = os.path.dirname(os.path.abspath(__file__))
META = os.path.join(HERE, "..", "zip", "META-INF", "com", "google", "android")


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(BUF), b""):
            h.update(block)
    return h.hexdigest()


def add_stream(zf, name, f, size):
    info = zipfile.ZipInfo(name, date_time=(2026, 12, 20, 0, 0, 0))
    info.compress_type = zipfile.ZIP_DEFLATED
    info.external_attr = 0o644 << 16
    info.file_size = size
    with zf.open(info, "w", force_zip64=False) as out:
        left = size
        while left:
            block = f.read(min(BUF, left))
            if not block:
                raise IOError("short read in " + name)
            out.write(block)
            left -= len(block)


def add_script(zf, name, path, mode):
    info = zipfile.ZipInfo(name, date_time=(2026, 12, 20, 0, 0, 0))
    info.compress_type = zipfile.ZIP_DEFLATED
    info.external_attr = mode << 16
    with open(path, "rb") as f:
        data = f.read().replace(b"\r\n", b"\n")
    zf.writestr(info, data)


def main(boot, system, vendor, out):
    sums = []
    for name, path in (("boot.img", boot), ("vendor.img", vendor), ("system.img", system)):
        print("hashing", name)
        size = os.path.getsize(path)
        bs = 1048576 if size % 1048576 == 0 else 4096
        if size % bs:
            sys.exit(name + ": size is not a multiple of 4096")
        sums.append("%s  %s  %d  %d  %d\n" % (sha256_file(path), name, size, bs, size // bs))

    with zipfile.ZipFile(out, "w", compresslevel=6, allowZip64=False) as zf:
        add_script(zf, "META-INF/com/google/android/update-binary",
                   os.path.join(META, "update-binary"), 0o755)
        add_script(zf, "META-INF/com/google/android/updater-script",
                   os.path.join(META, "updater-script"), 0o644)
        zf.writestr("sha256sums.txt", "".join(sums))
        for name, path in (("boot.img", boot), ("vendor.img", vendor)):
            print("adding", name)
            with open(path, "rb") as f:
                add_stream(zf, name, f, os.path.getsize(path))
        size = os.path.getsize(system)
        with open(system, "rb") as f:
            n = 0
            while n * CHUNK < size:
                part = "system.img.%02d" % n
                print("adding", part)
                add_stream(zf, part, f, min(CHUNK, size - n * CHUNK))
                n += 1
    print("wrote", out, os.path.getsize(out), "bytes")


if __name__ == "__main__":
    if len(sys.argv) != 5:
        sys.exit(__doc__)
    main(*sys.argv[1:])
