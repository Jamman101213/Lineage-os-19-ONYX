#!/usr/bin/env bash
# Build the update flasher: the onyx_flasher binary and the ramdisk that
# boots it.
#
#   tools/build-flasher.sh OUTDIR [FONT.ttf]
#
# Writes OUTDIR/onyx_flasher (goes to /system/bin) and
# OUTDIR/flasher-ramdisk.gz (goes to /system/etc/onyx). FONT re-renders
# flasher/glyphs.bin first (tools/render-flasher-text.py).
#
# Needs Rust with the aarch64-unknown-linux-musl target
# (rustup target add aarch64-unknown-linux-musl). The result is fully
# static, so it runs as /init before anything else is mounted.
set -euo pipefail
OUT=${1:?usage: build-flasher.sh OUTDIR [FONT.ttf]}
ROOT=$(cd "$(dirname "$0")/.." && (pwd -W 2>/dev/null || pwd))   # Windows path under Git Bash, for python
mkdir -p "$OUT"

if [ -n "${2:-}" ]; then
    python -I "$ROOT/tools/render-flasher-text.py" "$2" "$ROOT/flasher/glyphs.bin"
fi

rustc --edition 2021 --target aarch64-unknown-linux-musl \
    -C opt-level=2 -C panic=abort -C strip=symbols -C codegen-units=1 \
    -C linker=rust-lld -C linker-flavor=ld.lld -C target-feature=+crt-static \
    "$ROOT/flasher/main.rs" -o "$OUT/onyx_flasher"

# Ramdisk: /init plus the empty mount points. The gzip header carries the
# name "onyx-flasher", which is how prepare spots a boot partition that
# already holds the flasher.
python -I - "$OUT/onyx_flasher" "$OUT/flasher-ramdisk.gz" <<'PY'
import gzip, io, sys
init, out = sys.argv[1], sys.argv[2]

def entry(name, mode, data=b"", ino=[300000]):
    ino[0] += 1
    nb = name.encode() + b"\0"
    hdr = "070701" + "".join("%08X" % v for v in (
        ino[0], mode, 0, 0, 1, 0, len(data), 0, 0, 0, 0, len(nb), 0))
    b = hdr.encode() + nb
    b += b"\0" * (-len(b) % 4)
    b += data + b"\0" * (-len(data) % 4)
    return b

cpio = b""
for d in ("dev", "proc", "sys", "data"):
    cpio += entry(d, 0o040755)
cpio += entry("init", 0o100750, open(init, "rb").read())
cpio += entry("TRAILER!!!", 0)
cpio += b"\0" * (-len(cpio) % 512)
buf = io.BytesIO()
with gzip.GzipFile(filename="onyx-flasher", mode="wb", fileobj=buf, mtime=0, compresslevel=9) as g:
    g.write(cpio)
open(out, "wb").write(buf.getvalue())
print("ramdisk", out, len(buf.getvalue()), "bytes")
PY
ls -l "$OUT/onyx_flasher" "$OUT/flasher-ramdisk.gz"
