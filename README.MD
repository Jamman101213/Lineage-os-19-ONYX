# LineageOS 19 (Android 12) for the Amazon Fire HD 8 (2020)

> **Work in progress.** There is no Android 12 build to download yet. The current status is below.

An unofficial port of LineageOS 19 (Android 12) to the Amazon Fire HD 8 and HD 8 Plus, 10th generation (2020). The device codename is **onyx**.

## Device

| | |
|---|---|
| Device | Amazon Fire HD 8 / HD 8 Plus (10th gen, 2020) |
| Codename | onyx |
| SoC | MediaTek MT8168 |
| Kernel | 4.14 |
| Architecture | arm64 (arm64-v8a, armeabi-v7a) |
| Treble | Yes, VNDK 30 |
| Partition layout | A-only (not A/B), no dynamic partitions |
| System partition | 2.9 GB |
| Base | LineageOS 18.1 (Android 11) for onyx |

## Status

| Step | Status |
|---|---|
| Unlock and device check (Treble, VNDK, partition map) | Done |
| Back up the device-specific partitions | Done |
| Recovery check (TWRP over adb, root, access to `system`) | Done |
| Pick an arm64 Android 12 / LineageOS 19 GSI that fits in 2.9 GB | Done |
| Test flash: GSI on the onyx 18.1 boot and vendor | Done: boots to setup |
| Hardware check: display, touch, Wi-Fi, audio, camera | Done: all work (camera with a vendor fix) |
| Fixes, then a proper LineageOS 19 onyx device tree | Next |

The plan is to run a LineageOS 19 GSI on the onyx 18.1 kernel and vendor first, then move to a proper device tree built from the 18.1 tree.

## GSI

The first test build is a LineageOS 19.1 GSI by Andy Yan: `lineage-19.1-20250606-UNOFFICIAL-arm64_bvN.img.gz`, from the [lineage-19.x folder on SourceForge](https://sourceforge.net/projects/andyyan-gsi/files/lineage-19.x/).

Why this one:
- **arm64:** onyx has a 64-bit userspace (`arm64-v8a`).
- **b (system-as-root):** onyx launched with Android 9, so `system` is mounted as `/`. The "b" images work on A-only system-as-root devices like this one.
- **v and N:** vanilla (no Google apps) and no superuser, which keeps the test simple.
- **Not vndklite:** the onyx 18.1 vendor ships a full VNDK 30.

| Image | Unpacked size | Space left in `system` (3,072 MiB) |
|---|---|---|
| arm64_bvN (chosen) | 2,022 MiB | 1,050 MiB |
| arm64_bgN-signed (with Google apps) | 2,754 MiB | 318 MiB |

## Test results (GSI on onyx)

The GSI boots to the LineageOS setup wizard in about 45 seconds. Tested with `lineage-19.1-20250606-UNOFFICIAL-arm64_bvN` on:
- the `boot.img` from the LineageOS 18.1 onyx 20261205 build (kernel 4.14.357), without Magisk
- the `vendor` from that same build

| Feature | Result |
|---|---|
| Boot | Works |
| Display | Works (800×1280, 213 dpi) |
| Touch | Driver loads (`goodix-ts`, full 800×1280 range) |
| Wi-Fi | Works (scans 2.4 and 5 GHz) |
| Bluetooth | Turns on |
| Audio | Works (tap sounds heard on the device) |
| Sensors, keymaster, gatekeeper, health, lights | HALs run |
| Camera | Works (rear and front, both `gc2375h`; live preview in the Camera app) after the [power manifest fix](#camera-fix) |
| Recents | No live app preview after the [onyx tweaks](#after-the-first-boot-onyx-tweaks): the last app stops when Recents opens |
| SELinux | Permissive (as in the 18.1 build) |

### Things that broke the boot

| Problem | Symptom | Fix |
|---|---|---|
| Magisk-patched or Fire OS `boot` | Kernel panic. Init can't load (`library "libc++.so" not found`), then the tablet drops into fastboot | Flash the stock `boot.img` from the 18.1 zip |
| Fire OS `vendor` (sepolicy 28.0.0) | `InitFatalReboot` because `secilc` can't open `mapping/28.0.0.cil`, then a reboot to recovery | Use the LineageOS 18.1 vendor |
| `boot` and `vendor` from different 18.1 builds | Boots, but Wi-Fi is dead: kernel modules don't load (`vermagic` 4.14.336 vs 4.14.357) | Take `boot` and `vendor` from the same 18.1 build |

### Camera fix

Without this fix, Android sees 0 cameras and the Camera app crashes. Android 12's `hwservicemanager` won't register MediaTek's `vendor.mediatek.hardware.power@2.0::IPower` unless its parent interface, `android.hardware.power@1.2::IPower`, is in the VINTF manifest. Without that registration the power stub exits, and `camerahalserver` waits for it forever without registering the camera provider.

The fix is to add [`vendor/etc/vintf/manifest/onyx_power_superclass.xml`](vendor/etc/vintf/manifest/onyx_power_superclass.xml) to the `vendor` partition. With root adb:

```
adb root
adb shell mount -o remount,rw /vendor
adb push vendor/etc/vintf/manifest/onyx_power_superclass.xml /vendor/etc/vintf/manifest/
adb shell "chmod 644 /vendor/etc/vintf/manifest/onyx_power_superclass.xml; chcon u:object_r:vendor_configs_file:s0 /vendor/etc/vintf/manifest/onyx_power_superclass.xml"
adb reboot
```

Some vendor services, including the power stub and `camerahalserver`, have no SELinux domain under Android 12. They run as `u:r:init:s0`, which works only because SELinux is permissive. A proper device tree needs to label them.

To get a raw vendor image from the 18.1 zip, decompress `vendor.new.dat.br` with brotli, then rebuild the image from it with `vendor.transfer.list` (sdat2img).

### Flashing the GSI

From hacked fastboot (`fastboot flash system` splits the 2 GB image into 128 MB chunks automatically):

```
fastboot flash system lineage-19.1-20250606-UNOFFICIAL-arm64_bvN.img
fastboot oem reboot-recovery
```

Then in TWRP, wipe data and cache. This keeps internal storage:

```
adb shell "twrp wipe data; twrp wipe cache"
adb reboot
```

This hacked fastboot doesn't support `fastboot boot`, so every test needs a real flash.

### After the first boot: onyx tweaks

[`tools/onyx-gsi-tweaks.sh`](tools/onyx-gsi-tweaks.sh) applies everything the GSI needs on onyx in one run. It's safe to run more than once.

| Change | Why |
|---|---|
| Camera fix (power manifest fragment) | See [Camera fix](#camera-fix) |
| Model "Fire HD 8 (2020)", brand and manufacturer "Amazon" | The GSI shows "Phh-Treble vanilla" |
| LineageOS version `19.1-20261220-UNOFFICIAL-onyx`, build date 2026-12-20 | The GSI shows its own build (`arm64_bvN`, 2025-06-06) |
| Build number ends with "Ported to Android 12 by Jammantech" | Port credit, on the last line of Settings → About tablet |
| App heaps 8m / 128m / 256m (were 16m / 192m / 512m) | Phone values let one app push everything else out of the 2 GB of RAM |
| `persist.sys.sf.color_saturation` 1.0 (was 1.1) | Anything other than 1.0 makes SurfaceFlinger compose every frame on the GPU |
| Animations at 0.5× | Less rendering work, and the UI feels faster |
| Trebuchet without the Quickstep live tile | Otherwise the last app (e.g. the camera preview) keeps running inside Recents |

The GSI's `system` image uses the ext4 `shared_blocks` feature, so the kernel only mounts it read-only. The script therefore puts every property in a marked block at the end of `/vendor/build.prop`: on Android 12, vendor props override the system ones.

**Launcher.** Trebuchet reads its debug-flag overrides only on `eng` builds, so the live tile can't be turned off with a setting. [`tools/patch-trebuchet-livetile.py`](tools/patch-trebuchet-livetile.py) changes the flag's default in the APK, which is then re-signed with the public AOSP testkey (same signature as the original). Android rejects it as an app update, so the script bind-mounts it over the system copy from an init script on `vendor`. The APK is stored in `/data/onyx`, so a data wipe brings back the stock launcher.

```
adb root
adb pull /system/system_ext/priv-app/TrebuchetQuickStep/TrebuchetQuickStep.apk stock.apk
python tools/patch-trebuchet-livetile.py stock.apk unsigned.apk
zipalign -f -p 4 unsigned.apk aligned.apk
apksigner sign --key testkey.pk8 --cert testkey.x509.pem --out TrebuchetQuickStep.apk aligned.apk
adb push TrebuchetQuickStep.apk /data/local/tmp/
adb push tools/onyx-gsi-tweaks.sh /data/local/tmp/
adb shell sh /data/local/tmp/onyx-gsi-tweaks.sh
adb reboot
```

`zipalign` and `apksigner` come with the Android SDK build-tools. The testkey is in the AOSP source under `build/target/product/security/`.

After a fresh install it also helps to compile the apps once: `adb shell cmd package bg-dexopt-job`.

## Recovery

[`recovery/twrp-3.7.0_9-0-onyx.img`](recovery/twrp-3.7.0_9-0-onyx.img) is TWRP 3.7.0_9-0 for onyx, built by r0rt1z. It's a raw recovery image, not a flashable zip. Check it against [the SHA-256 file](recovery/twrp-3.7.0_9-0-onyx.img.sha256) before flashing.

Your bootloader must already be unlocked. See the [unlock / root / TWRP thread on XDA](https://xdaforums.com/t/unlock-root-twrp-unbrick-amazon-fire-hd-8-hd-8-plus-10th-gen-2020-onyx.4808149/).

To flash it from a running system with root adb (Developer options → Rooted debugging):

```
adb root
adb push recovery/twrp-3.7.0_9-0-onyx.img /sdcard/
adb shell dd if=/sdcard/twrp-3.7.0_9-0-onyx.img of=/dev/block/by-name/recovery
adb reboot recovery
```

## Back up before you flash

Back up your device-specific partitions first. Some of them (`keys`, `kb`, `dkb`, `nvcfg`) are unique to each tablet and can't be replaced from anyone else's backup. **Never share or upload them.**

```
adb root
adb shell "mkdir -p /sdcard/backup && for p in boot recovery vendor lk tee1 tee2 keys kb dkb boot_para nvcfg metadata misc; do dd if=/dev/block/by-name/$p of=/sdcard/backup/$p.img; done"
adb pull /sdcard/backup
```

## Disclaimer

Flashing custom software can brick your device. You do this at your own risk. This project is not affiliated with Amazon or the LineageOS project.
