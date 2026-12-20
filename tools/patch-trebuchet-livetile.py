#!/usr/bin/env python3
"""Turn off the Quickstep "live tile" in the GSI's Trebuchet launcher.

With the live tile on, the last app keeps running and rendering inside
Recents. On onyx that means the camera preview keeps running behind the
app list, which slows the whole tablet down. Trebuchet only reads its
debug-flag overrides on "eng" builds, and the GSI is "userdebug", so the
flag's default has to be changed in the code itself.

The patch changes one register in FeatureFlags.<clinit>: the call that
creates ENABLE_QUICKSTEP_LIVE_TILE passes v1 (false) instead of v2 (true),
the same as the KEYGUARD_ANIMATION call just before it.

Usage:
  adb pull /system/system_ext/priv-app/TrebuchetQuickStep/TrebuchetQuickStep.apk
  python patch-trebuchet-livetile.py TrebuchetQuickStep.apk unsigned.apk
  zipalign -f -p 4 unsigned.apk aligned.apk
  apksigner sign --key testkey.pk8 --cert testkey.x509.pem \
      --out TrebuchetQuickStep.apk aligned.apk

The APK is signed with the public AOSP testkey
(platform/build target/product/security/testkey.*, certificate SHA-256
a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc), so the
re-signed copy has the same signature as the original. It is only valid
for lineage-19.1-20250606-UNOFFICIAL-arm64_bvN: the offsets are checked
and the script refuses to patch anything else.
"""
import hashlib
import struct
import sys
import zipfile
import zlib

DEX = "classes4.dex"
LIVE_TILE_CALL = 0x19941A    # invoke-static {v0, v2, v3} getDebugFlag
KEYGUARD_CALL = 0x1993F2     # invoke-static {v0, v1, v3} getDebugFlag
ORIGINAL = bytes.fromhex("7130ae1f2003")
PATCHED = bytes.fromhex("7130ae1f1003")


def main(src, dst):
    apk = zipfile.ZipFile(src)
    dex = bytearray(apk.read(DEX))

    here = bytes(dex[LIVE_TILE_CALL:LIVE_TILE_CALL + 6])
    if here == PATCHED:
        sys.exit("already patched")
    if here != ORIGINAL or bytes(dex[KEYGUARD_CALL:KEYGUARD_CALL + 6]) != PATCHED:
        sys.exit("unexpected bytes: not the Trebuchet from the 20250606 GSI")

    dex[LIVE_TILE_CALL + 4] = 0x10
    dex[12:32] = hashlib.sha1(bytes(dex[32:])).digest()
    dex[8:12] = struct.pack("<I", zlib.adler32(bytes(dex[12:])) & 0xFFFFFFFF)

    skip = {"META-INF/MANIFEST.MF", "META-INF/CERT.SF", "META-INF/CERT.RSA"}
    with zipfile.ZipFile(dst, "w") as out:
        for info in apk.infolist():
            if info.filename in skip:
                continue
            data = bytes(dex) if info.filename == DEX else apk.read(info.filename)
            new = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            new.compress_type = info.compress_type
            new.external_attr = info.external_attr
            out.writestr(new, data)
    print("patched:", dst)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2])
