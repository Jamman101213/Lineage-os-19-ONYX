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
| Pick an arm64 Android 12 / LineageOS 19 GSI that fits in 2.9 GB | Next |
| Test flash: GSI on the onyx 18.1 boot and vendor | Not started |
| Hardware check: display, touch, Wi-Fi, audio, camera | Not started |
| Fixes, then a proper LineageOS 19 onyx device tree | Not started |

The plan is to run a LineageOS 19 GSI on the onyx 18.1 kernel and vendor first, then move to a proper device tree built from the 18.1 tree.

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
