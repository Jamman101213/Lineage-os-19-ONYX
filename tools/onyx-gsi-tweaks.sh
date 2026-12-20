#!/system/bin/sh
# Device identity, build info and performance tweaks for the
# LineageOS 19.1 arm64_bvN GSI on the Amazon Fire HD 8 2020 (onyx).
#
# Run on the device as root (from a PC):
#   adb root
#   adb push tools/onyx-gsi-tweaks.sh /data/local/tmp/
#   adb shell sh /data/local/tmp/onyx-gsi-tweaks.sh
#   adb reboot
#
# Safe to run more than once.
#
# The GSI's system image uses the ext4 "shared_blocks" feature, so the
# kernel only mounts it read-only. Instead of editing system, the values
# go into /vendor/build.prop: on Android 12, init loads vendor after
# system and system_ext, and a later file overrides an earlier one.

BUILD_DATE_TXT="Sun Dec 20 17:53:04 UTC 2026"
BUILD_DATE_UTC="1797789184"
BUILD_TAG="20261220"
LINEAGE_VERSION="19.1-${BUILD_TAG}-UNOFFICIAL-onyx"
LINEAGE_DISPLAY="19-${BUILD_TAG}-UNOFFICIAL-onyx"
# Build number: the last line of Settings > About tablet.
DISPLAY_ID="lineage_onyx-userdebug 12 SQ3A.220705.004 ${BUILD_TAG} · Ported to Android 12 by Jammantech"

set -e
[ "$(id -u)" = 0 ] || { echo "run as root (adb root)"; exit 1; }

VND=/vendor/build.prop
BEGIN="# >>> onyx-gsi-tweaks"
END="# <<< onyx-gsi-tweaks"

blockdev --setrw /dev/block/by-name/vendor
mount -o remount,rw /vendor

# Drop an earlier copy of the block, then append a fresh one.
tmp=/data/local/tmp/vendor_build.prop.$$
awk -v b="$BEGIN" -v e="$END" '$0==b{skip=1} !skip{print} $0==e{skip=0}' $VND > $tmp

cat >> $tmp <<EOF
$BEGIN
# 1. Device identity. Without these, Settings shows the GSI's
#    "Phh-Treble vanilla" (from the product partition).
ro.product.brand=Amazon
ro.product.manufacturer=Amazon
ro.product.model=Fire HD 8 (2020)
ro.product.system.brand=Amazon
ro.product.system.manufacturer=Amazon
ro.product.system.model=Fire HD 8 (2020)
ro.product.system_ext.brand=Amazon
ro.product.system_ext.manufacturer=Amazon
ro.product.system_ext.model=Fire HD 8 (2020)
# 2. LineageOS version, build date and build number.
ro.lineage.version=$LINEAGE_VERSION
ro.modversion=$LINEAGE_VERSION
ro.lineage.display.version=$LINEAGE_DISPLAY
ro.lineage.device=onyx
ro.build.display.id=$DISPLAY_ID
ro.build.date=$BUILD_DATE_TXT
ro.build.date.utc=$BUILD_DATE_UTC
ro.system.build.date=$BUILD_DATE_TXT
ro.system.build.date.utc=$BUILD_DATE_UTC
# 3. App heap sizes for a 2 GB device (replaces the phone values of
#    192m / 512m, which let apps push everything else out of RAM).
dalvik.vm.heapstartsize=8m
dalvik.vm.heapgrowthlimit=128m
dalvik.vm.heapsize=256m
$END
EOF

cat $tmp > $VND
rm -f $tmp
chmod 644 $VND

# Camera fix: declare the power@1.2 parent interface so Android 12 lets
# MediaTek's power@2.0 stub register; camerahalserver waits for it.
# (Same file as vendor/etc/vintf/manifest/onyx_power_superclass.xml.)
cat > /vendor/etc/vintf/manifest/onyx_power_superclass.xml <<'EOF'
<manifest version="1.0" type="device">
    <hal format="hidl">
        <name>android.hardware.power</name>
        <transport>hwbinder</transport>
        <version>1.2</version>
        <interface>
            <name>IPower</name>
            <instance>default</instance>
        </interface>
    </hal>
</manifest>
EOF
chmod 644 /vendor/etc/vintf/manifest/onyx_power_superclass.xml
chcon u:object_r:vendor_configs_file:s0 /vendor/etc/vintf/manifest/onyx_power_superclass.xml
sync
mount -o remount,ro /vendor || true

# 4. Display: a colour saturation other than 1.0 forces SurfaceFlinger
#    to compose every frame on the GPU, which is expensive on the Mali-G52.
setprop persist.sys.sf.color_saturation 1.0

# 5. Animations at half speed: the UI feels faster and does less work.
settings put global window_animation_scale 0.5
settings put global transition_animation_scale 0.5
settings put global animator_duration_scale 0.5

# 6. Launcher: use a Trebuchet with the Quickstep "live tile" off, so the
#    last app (e.g. the camera preview) stops when Recents opens.
#    Build the APK on the PC with tools/patch-trebuchet-livetile.py and
#    push it to /data/local/tmp/TrebuchetQuickStep.apk first.
#    It can't be installed as an app update (Android rejects its
#    permission declarations from /data), and system is read-only, so an
#    init script bind-mounts it over the original before Android starts.
#    The APK lives in /data/onyx because vendor has only ~19 MB free; a
#    data wipe removes it and the stock launcher comes back.
NEW_APK=/data/local/tmp/TrebuchetQuickStep.apk
if [ -f $NEW_APK ]; then
    mkdir -p /data/onyx
    chmod 755 /data/onyx
    cp $NEW_APK /data/onyx/TrebuchetQuickStep.apk
    rm -f $NEW_APK
    chmod 644 /data/onyx/TrebuchetQuickStep.apk
    chcon u:object_r:system_file:s0 /data/onyx/TrebuchetQuickStep.apk

    blockdev --setrw /dev/block/by-name/vendor
    mount -o remount,rw /vendor
    cat > /vendor/etc/init/onyx_launcher_overlay.rc <<'EOF'
# Replace Trebuchet with a copy whose Quickstep live tile is off
# (see tools/patch-trebuchet-livetile.py in the onyx repo).
on post-fs-data
    mount none /data/onyx/TrebuchetQuickStep.apk /system/system_ext/priv-app/TrebuchetQuickStep/TrebuchetQuickStep.apk bind
EOF
    chmod 644 /vendor/etc/init/onyx_launcher_overlay.rc
    chcon u:object_r:vendor_configs_file:s0 /vendor/etc/init/onyx_launcher_overlay.rc
    sync
    mount -o remount,ro /vendor || true
    echo "launcher: patched Trebuchet installed"
else
    echo "launcher: $NEW_APK not found, skipped"
fi

echo "done: reboot to apply"
