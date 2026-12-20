#!/system/bin/sh
# Build the onyx fixes into the system and vendor images.
#
# Runs on the tablet as root, under a booted Android 12 (it needs the
# loop device and SELinux labels). tools/build-flashable-zip.sh pushes
# the inputs and calls this script; you normally don't run it by hand.
#
#   sh onyx-edit-images.sh WORKDIR [VERSION]
#
# VERSION is the updater version number (ro.onyx.version), default 1.0.
# The "Software updates" app installs a GitHub release only if its tag
# is a higher version than this, so bump it for every release.
#
# WORKDIR must contain:
#   system.img                 the GSI, already grown to 3 GiB and with
#                              shared_blocks removed (e2fsck -E unshare_blocks)
#   vendor.img                 the vendor from the LineageOS 18.1 onyx zip
#   TrebuchetQuickStep.apk     launcher with the live tile off
#                              (tools/patch-trebuchet-livetile.py)
#   OnyxUpdater.apk            the "Software updates" app (tools/build-updater.sh)
#   onyx_flasher               the update flasher (tools/build-flasher.sh)
#   flasher-ramdisk.gz         the ramdisk that boots it (tools/build-flasher.sh)

set -e
W="$1"
ONYX_VERSION="${2:-1.0}"
[ -n "$W" ] && [ -d "$W" ] || { echo "usage: $0 WORKDIR"; exit 1; }
[ "$(id -u)" = 0 ] || { echo "run as root"; exit 1; }
cd "$W"

BUILD_DATE_TXT="Sun Dec 20 17:53:04 UTC 2026"
BUILD_DATE_UTC="1797789184"
BUILD_TAG="20261220"
LINEAGE_VERSION="19.1-${BUILD_TAG}-UNOFFICIAL-onyx"
LINEAGE_DISPLAY="19-${BUILD_TAG}-UNOFFICIAL-onyx"
DISPLAY_ID="lineage_onyx-userdebug 12 SQ3A.220705.004 ${BUILD_TAG} · Ported to Android 12 by Jammantech"
BRAND="Amazon"
MANUFACTURER="Amazon"
MODEL="Fire HD 8 (2020)"

# setp FILE KEY VALUE: replace KEY=... or append it. Values may hold spaces.
setp() {
    awk -v k="$2" -v v="$3" 'BEGIN{d=0} index($0,k"=")==1{print k"="v; d=1; next} {print} END{if(!d) print k"="v}' "$1" > "$1.new"
    cat "$1.new" > "$1"
    rm -f "$1.new"
}

cleanup() {
    umount "$W/sys" 2>/dev/null || true
    umount "$W/ven" 2>/dev/null || true
}
trap cleanup EXIT

mkdir -p sys ven
mount -o loop,rw -t ext4 system.img sys
mount -o loop,rw -t ext4 vendor.img ven

S=sys/system

# ---- system: identity, version, build number ------------------------------
setp $S/build.prop ro.product.system.brand "$BRAND"
setp $S/build.prop ro.product.system.manufacturer "$MANUFACTURER"
setp $S/build.prop ro.product.system.model "$MODEL"
setp $S/build.prop ro.build.display.id "$DISPLAY_ID"
setp $S/build.prop ro.build.date "$BUILD_DATE_TXT"
setp $S/build.prop ro.build.date.utc "$BUILD_DATE_UTC"
setp $S/build.prop ro.system.build.date "$BUILD_DATE_TXT"
setp $S/build.prop ro.system.build.date.utc "$BUILD_DATE_UTC"
setp $S/build.prop ro.lineage.version "$LINEAGE_VERSION"
setp $S/build.prop ro.modversion "$LINEAGE_VERSION"
setp $S/build.prop ro.lineage.display.version "$LINEAGE_DISPLAY"
setp $S/build.prop ro.lineage.device onyx
setp $S/build.prop ro.onyx.version "$ONYX_VERSION"

setp $S/system_ext/etc/build.prop ro.product.system_ext.brand "$BRAND"
setp $S/system_ext/etc/build.prop ro.product.system_ext.manufacturer "$MANUFACTURER"
setp $S/system_ext/etc/build.prop ro.product.system_ext.model "$MODEL"

setp $S/product/etc/build.prop ro.product.product.brand "$BRAND"
setp $S/product/etc/build.prop ro.product.product.manufacturer "$MANUFACTURER"
setp $S/product/etc/build.prop ro.product.product.model "$MODEL"
setp $S/product/etc/build.prop ro.product.build.date "$BUILD_DATE_TXT"
setp $S/product/etc/build.prop ro.product.build.date.utc "$BUILD_DATE_UTC"

# ---- system: launcher without the Quickstep live tile ----------------------
T=$S/system_ext/priv-app/TrebuchetQuickStep
cat TrebuchetQuickStep.apk > $T/TrebuchetQuickStep.apk
rm -rf $T/oat    # prebuilt odex only matches the stock APK

# ---- system: "Software updates" app ------------------------------------------
# In /system/app (not priv-app): it gets its permissions from the platform
# signature, and Settings only shows entries from system apps.
mkdir -p $S/app/OnyxUpdater
cat OnyxUpdater.apk > $S/app/OnyxUpdater/OnyxUpdater.apk
chmod 755 $S/app/OnyxUpdater
chmod 644 $S/app/OnyxUpdater/OnyxUpdater.apk
chcon -R u:object_r:system_file:s0 $S/app/OnyxUpdater

# ---- system: update flasher -------------------------------------------------
# onyx_flasher prepare (run by init as root when the updater app asks) puts
# the flasher into the boot partition; the ramdisk is what it boots.
cat onyx_flasher > $S/bin/onyx_flasher
chmod 755 $S/bin/onyx_flasher
chcon u:object_r:system_file:s0 $S/bin/onyx_flasher
mkdir -p $S/etc/onyx
cat flasher-ramdisk.gz > $S/etc/onyx/flasher-ramdisk.gz
chmod 644 $S/etc/onyx/flasher-ramdisk.gz

# ---- system: one-time defaults on first boot -------------------------------
mkdir -p $S/etc/onyx
cat > $S/etc/onyx/firstboot.sh <<'EOF'
#!/system/bin/sh
# Defaults for onyx, applied once (the user can change them later).
[ "$(getprop persist.sys.onyx.defaults)" = 1 ] && exit 0
# Saturation other than 1.0 forces GPU composition on every frame.
setprop persist.sys.sf.color_saturation 1.0
# Half-speed animations: less rendering, snappier feel.
settings put global window_animation_scale 0.5
settings put global transition_animation_scale 0.5
settings put global animator_duration_scale 0.5
setprop persist.sys.onyx.defaults 1
EOF
cat > $S/etc/init/onyx.rc <<'EOF'
service onyx_firstboot /system/bin/sh /system/etc/onyx/firstboot.sh
    user root
    group root
    seclabel u:r:su:s0
    oneshot
    disabled

on property:sys.boot_completed=1
    start onyx_firstboot

# Software updates: puts the update flasher into the boot partition.
service onyx_update_prepare /system/bin/onyx_flasher prepare
    user root
    group root
    seclabel u:r:su:s0
    oneshot
    disabled

on property:sys.onyx.update=prepare
    start onyx_update_prepare
EOF
chmod 755 $S/etc/onyx
chmod 644 $S/etc/onyx/firstboot.sh $S/etc/init/onyx.rc
chcon u:object_r:system_file:s0 $S/etc/onyx $S/etc/onyx/firstboot.sh $S/etc/onyx/flasher-ramdisk.gz $S/etc/init/onyx.rc

# ---- vendor: camera fix and app heaps ---------------------------------------
cat > ven/etc/vintf/manifest/onyx_power_superclass.xml <<'EOF'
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
chmod 644 ven/etc/vintf/manifest/onyx_power_superclass.xml
chcon u:object_r:vendor_configs_file:s0 ven/etc/vintf/manifest/onyx_power_superclass.xml

setp ven/build.prop dalvik.vm.heapstartsize 8m
setp ven/build.prop dalvik.vm.heapgrowthlimit 128m
setp ven/build.prop dalvik.vm.heapsize 256m

sync
cleanup
trap - EXIT

e2fsck -fy system.img >/dev/null 2>&1 || true
e2fsck -fn system.img
e2fsck -fy vendor.img >/dev/null 2>&1 || true
e2fsck -fn vendor.img
echo "images edited (version $ONYX_VERSION)"
