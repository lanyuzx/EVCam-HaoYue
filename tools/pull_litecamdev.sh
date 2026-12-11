#!/system/bin/sh
# Pull the vendor LiteCamera library from the head unit for offline analysis.
#
# Run this ON THE CAR (adb shell, or a root terminal). It copies
# liblitecamdev.so out of /vendor into a world-readable place and prints
# where to fetch it from.
#
#   adb push tools/pull_litecamdev.sh /data/local/tmp/
#   adb shell "su -c 'sh /data/local/tmp/pull_litecamdev.sh'"
#   adb pull /sdcard/evcam_dump/liblitecamdev.so .
#
# The library is vendor firmware. Only use the dump to verify that the hook
# still matches; never bundle it into the APK or push it back to /vendor.

set -u

OUT_DIR="${1:-/sdcard/evcam_dump}"
LIB_NAME="liblitecamdev.so"

echo "=== EVCam LiteCamera dump ==="
echo "target: $LIB_NAME"
echo "output: $OUT_DIR"

mkdir -p "$OUT_DIR" || {
    echo "ERR: cannot create $OUT_DIR"
    exit 1
}
chmod 777 "$OUT_DIR" 2>/dev/null

# Candidates, most specific first. 64-bit before 32-bit.
for src in \
    "/vendor/lib64/$LIB_NAME" \
    "/vendor/lib/$LIB_NAME" \
    "/system/lib64/$LIB_NAME" \
    "/system/lib/$LIB_NAME" \
    "/system_ext/lib64/$LIB_NAME" \
    "/odm/lib64/$LIB_NAME"
do
    if [ -f "$src" ]; then
        echo "found: $src"
        cp -f "$src" "$OUT_DIR/$LIB_NAME" 2>/dev/null || {
            echo "ERR: copy failed for $src"
            exit 2
        }
        chmod 644 "$OUT_DIR/$LIB_NAME" 2>/dev/null
        SIZE=$(ls -l "$OUT_DIR/$LIB_NAME" 2>/dev/null | awk '{print $4}')
        echo "OK: $OUT_DIR/$LIB_NAME (${SIZE:-?} bytes)"
        echo "PULL_PATH=$OUT_DIR/$LIB_NAME"
        exit 0
    fi
done

echo "ERR: $LIB_NAME not found in any known vendor path."
echo "Hint: run 'ls -l /vendor/lib64 | grep -i litec' to see what this unit ships."
exit 3
