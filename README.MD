# LineageOS 19 (Android 12) for the Amazon Fire HD 8 (2020)

> **Work in progress.** The first flashable build (`lineage-19.1-20261220-UNOFFICIAL-onyx.zip`) installs and boots from TWRP. It isn't published for download yet.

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
| Fixes built into a TWRP-flashable zip (no source build) | Done: installs and boots |
| Software updates from GitHub releases, installed from Settings with our own flasher (no recovery needed) | Done |
| SELinux labels for the vendor services, enforcing mode | Not started |

This port doesn't build Android from source (that needs about 300 GB). It takes the LineageOS 19.1 GSI, the onyx 18.1 kernel and vendor, builds the fixes into those images, and packs them into one zip you flash in TWRP. See [Building the flashable zip](#building-the-flashable-zip).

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
| Recents | No live app preview with the [patched launcher](#building-the-flashable-zip): the last app stops when Recents opens |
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

### Older method: tweaks on a running GSI

The [zip](#installing-the-zip) replaces this method. It's kept for reference. [`tools/onyx-gsi-tweaks.sh`](tools/onyx-gsi-tweaks.sh) applies everything the GSI needs on onyx in one run. It's safe to run more than once.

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

## Installing the zip

You need an unlocked tablet with TWRP (see [Recovery](#recovery)). Back up first (see [Back up before you flash](#back-up-before-you-flash)).

1. Copy `lineage-19.1-20261220-UNOFFICIAL-onyx.zip` to the tablet and boot into TWRP.
2. Coming from Fire OS or any other ROM: **Wipe → Format Data** or a factory reset. Updating this same build: no wipe needed.
3. **Install** the zip. It writes `boot`, `vendor` and `system`, checks all three against SHA-256 sums in the zip, and stops if anything doesn't match.
4. Reboot. The first boot takes about a minute.

The zip refuses to install on anything that isn't onyx. It doesn't touch `lk`, `tee1`/`tee2`, `recovery` or the per-device partitions.

## Building the flashable zip

The zip is built from images, not from source. Inputs:

| Input | From |
|---|---|
| `lineage-19.1-20250606-UNOFFICIAL-arm64_bvN.img` | [Andy Yan's GSI](#gsi), unpacked from `.img.gz` |
| `boot.img` | the LineageOS 18.1 onyx 20261205 zip (stock, no Magisk) |
| `vendor.img` | the same 18.1 zip: `vendor.new.dat.br` → brotli → sdat2img |
| patched `TrebuchetQuickStep.apk` | [`tools/patch-trebuchet-livetile.py`](tools/patch-trebuchet-livetile.py), signed with the AOSP testkey |
| `OnyxUpdater.apk` | [`tools/build-updater.sh`](tools/build-updater.sh), signed with the AOSP platform key (see [Software updates](#software-updates)) |
| `onyx_flasher`, `flasher-ramdisk.gz` | [`tools/build-flasher.sh`](tools/build-flasher.sh) (Rust, `aarch64-unknown-linux-musl` target; see [The update flasher](#the-update-flasher)) |

Editing ext4 images needs Android 12's `e2fsck`, so the images are edited on a tablet that's running this port (rooted debugging on). The work directory needs about 4 GB free on `/data`.

```
adb root
adb shell mkdir -p /data/onyx_build
adb push lineage-19.1-20250606-UNOFFICIAL-arm64_bvN.img /data/onyx_build/system.img
adb push vendor.img /data/onyx_build/vendor.img
adb push TrebuchetQuickStep.apk /data/onyx_build/
adb push OnyxUpdater.apk /data/onyx_build/
adb push onyx_flasher flasher-ramdisk.gz /data/onyx_build/
adb push tools/onyx-edit-images.sh /data/onyx_build/

# Grow system to the 3 GiB partition and drop shared_blocks so it can be edited
adb shell "cd /data/onyx_build && truncate -s 3221225472 system.img && resize2fs system.img && e2fsck -fy -E unshare_blocks system.img"

# Build the fixes in. The last argument is the version the updater compares
# against GitHub release tags: use the tag you're about to release.
adb shell sh /data/onyx_build/onyx-edit-images.sh /data/onyx_build 1.0

adb pull /data/onyx_build/system.img
adb pull /data/onyx_build/vendor.img
python tools/make-zip.py boot.img system.img vendor.img lineage-19.1-20261220-UNOFFICIAL-onyx.zip
```

[`tools/onyx-edit-images.sh`](tools/onyx-edit-images.sh) builds in:

| Change | Where |
|---|---|
| Model "Fire HD 8 (2020)", brand and manufacturer "Amazon" | system, system_ext and product `build.prop` |
| LineageOS version `19.1-20261220-UNOFFICIAL-onyx`, build date 2026-12-20 | system and product `build.prop` |
| Build number ending in "Ported to Android 12 by Jammantech" (last line of About tablet) | system `build.prop` |
| Trebuchet without the Quickstep live tile (prebuilt `oat/` removed) | system_ext |
| "Software updates" app, and `ro.onyx.version` (the version it compares release tags against) | `/system/app/OnyxUpdater`, system `build.prop` |
| Update flasher, its ramdisk, and the root service that installs it (`onyx_update_prepare`) | `/system/bin/onyx_flasher`, `/system/etc/onyx/flasher-ramdisk.gz`, `/system/etc/init/onyx.rc` |
| First-boot defaults: colour saturation 1.0, animations 0.5×, applied once | `/system/etc/init/onyx.rc` and `/system/etc/onyx/firstboot.sh` |
| Camera fix (power@1.2 manifest fragment) | vendor `etc/vintf/manifest/` |
| App heaps 8m / 128m / 256m for 2 GB of RAM | vendor `build.prop` |

[`tools/make-zip.py`](tools/make-zip.py) packs the images with the installer in [`zip/`](zip/META-INF/com/google/android/update-binary). System goes in as 1 GiB parts, so the zip doesn't need ZIP64. The installer runs under TWRP's busybox, which has two limits that shaped it:
- `head -c` fails on counts over 2 GiB, so it checks partitions with `dd`.
- The shell does 32-bit arithmetic, so the `dd` block counts are precomputed in `sha256sums.txt`.

## Software updates

Settings has a **Software updates** entry on its main list, just above System. The source is in [`updater/`](updater/).

- It reads the [latest release](https://github.com/Jamman101213/Lineage-os-19-ONYX/releases/latest) of this repository. If the release tag is a higher version than the installed `ro.onyx.version`, it offers the update. Tags compare as numbers, part by part: `1.1` > `1.0`, `1.10` > `1.9`, `v1.1` is the same as `1.1`, `1` is the same as `1.0`.
- The page shows the release title and its text with GitHub's formatting (headings, bold, italic, strikethrough, lists, code, links).
- It checks by itself once the tablet is online after boot, then every 3 hours. When an update is out it shows a notification, and tapping it opens the update page.
- **Update now** installs it without any recovery, so it works whatever recovery the tablet has (or none):
  1. Downloads the update into `/data/ota_package/update` and checks it. The page shows *Installing* with a percent and a bar.
  2. Puts the [update flasher](#the-update-flasher) into the `boot` partition and restarts normally. The page shows *Flashing* with a spinner.
  3. The flasher backs up the partitions it's about to replace, writes and checks the new images, then restarts into Android. This takes about 2–3 minutes.
  4. Back in Android, a notification says the update is installed (or what went wrong), and the update files are deleted. Apps and data stay. The notification gives the version the tablet is really on afterwards (`ro.onyx.version`), not the release tag, so a mislabelled release can't make it claim the wrong version.
- **Update history:** the page lists every install attempt (date, versions, and the reason for any failure). It's kept in the app's own storage under `/data`, so a factory reset clears it.
- It won't start below 30 % battery unless the charger is in. It needs about 8.5 GB free while it installs (the download, the unpacked images, and the flasher's backup of system and vendor).
- The same zip still installs from TWRP, as in [Installing the zip](#installing-the-zip).

### Publishing an update

1. Build the zip as in [Building the flashable zip](#building-the-flashable-zip), passing the new version (for example `1.1`) to `onyx-edit-images.sh`. The version inside the build must match the tag, or the tablet keeps offering the same update.
2. On GitHub, draft a release with the tag `1.1`. The title and text show on the tablet's update page, with their Markdown formatting.
3. Attach the update, either way:
   - **The zip** (as built above). A single file over 2 GB can't be attached, and this zip is about 1.2 GB, so it fits. The images inside are checked against its `sha256sums.txt`.
   - **Plain images**, attached to the release directly. They must be named `boot.img`, `vendor.img` and `system.img`; any of them can be left out (a boot-only update is just `boot.img`). A `system.img` over 2 GB can be split into `system.img.00`, `system.img.01`, … and they're joined in order. Each image is checked before anything is written: a boot image must start with `ANDROID!`, system and vendor must be ext4, and each must fit its partition. A zip holding images named the same way also works.
4. Publish. Tablets see it on their next check (at most 3 hours, or straight away from Settings → Software updates).

Releases marked **pre-release** or **draft** aren't offered: GitHub's "latest release" skips them.

### The update flasher

Android can't rewrite the `system` partition it's running from, and this port has no A/B slots or `update_engine`. Relying on a recovery would break for anyone with a different recovery, so updates are installed by a small flasher of our own instead. The source is in [`flasher/`](flasher/).

- **What it is:** the tablet's own kernel with a tiny ramdisk whose `/init` is `onyx_flasher`, a single static program (Rust, about 800 KB). It needs nothing else: no Android, no recovery, no shell. The ramdisk is stored in `/system/etc/onyx/flasher-ramdisk.gz`.
- **Getting there:** the app sets `sys.onyx.update=prepare`. Init then runs `onyx_flasher prepare` as root, which takes the installed boot image, swaps in the flasher ramdisk, and writes the result to `boot`. The original boot image is kept twice: at the end of the `boot` partition, behind an `ONYXORIG` trailer, and as `boot.old` in the update folder. Every write is read back and checked.
- **Flashing:** after a normal restart the flasher mounts `/data` (it must be unencrypted: the app checks `ro.crypto.state`) and reads the `job` file. It shows **BACKING UP…** while it copies the system and vendor partitions it's about to replace to `/data`, then **FLASHING…** / **VERIFYING…** while it writes each image and reads the partition back to compare it byte for byte. Boot goes last, so until the very end the tablet still boots into the flasher. If the update has no boot image, the original one is put back at the end. Progress goes on the framebuffer, and a log goes to `/data/ota_package/update/flasher.log` (kept as `/data/ota_package/last-update.log`).
- **If the power goes off part way:** `boot` still holds the flasher, so it starts again on the next power-on. The backup is only taken on the first attempt, so it's always the tablet as it was before the update.
- **If something fails,** the title turns red for 3 seconds and says what happened:
  - **FAILED**: writing or checking a partition went wrong, or three attempts were interrupted.
  - **UPDATE FILES MISSING**: the job or an image isn't there, or `/data` can't be mounted.
  - **UPDATE IS DAMAGED**: the files are there but wrong (a size doesn't match, an image isn't the kind its name says, or it doesn't fit its partition).

  Then it shows **RESTORING…** and undoes everything: it writes the backups of system and vendor back (each checked the same way), and puts the original boot image back. **RESTORED. RESTARTING…** follows, and the tablet starts on the version it had before. If even that fails, it stays on **COULDN'T RESTORE** so the tablet can be reinstalled with fastboot or a recovery.
- **Testing on the tablet:** `onyx_flasher selftest` rebuilds the installed boot image from its parts and checks that it comes out byte for byte the same. `onyx_flasher check` validates a staged job. A `simulate-failure <partition>` line in the job makes the flasher fail right after writing that partition, to test **RESTORING…**.
- **Text:** the screen text is pre-rendered from Roboto (the tablet's `/system/fonts/Roboto-Regular.ttf`, a variable font; titles use weight 700) by [`tools/render-flasher-text.py`](tools/render-flasher-text.py) into [`flasher/glyphs.bin`](flasher/glyphs.bin).

### Why the app needs the platform key

The app runs as the system user, so it can set the `sys.onyx.update` property and restart the tablet. That needs it signed with the same key as the GSI's framework: the public AOSP platform test key (certificate SHA-256 `c8a2e9bc…1192ab8`, from `build/target/product/security/platform.*` in the Android source).

To test against a different release feed: `adb shell setprop persist.sys.onyx.updater.api <URL of a releases/latest-style JSON>`. Set it to an empty value to go back to this repository.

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
