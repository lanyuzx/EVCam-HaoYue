#!/system/bin/sh
# Run on the car with root, e.g. from 甲壳虫 ADB 助手:
#   su 0 sh /sdcard/on_car_install.sh
#
# It:
#   1. checks EVCam is installed
#   2. grants storage permissions (best effort)
#   3. launches EVCam once so it creates its local ADB key
#   4. appends the key to /data/misc/adb/adb_keys
#   5. enables ADB TCP 5555 persistently
#
# After INSTALL_OK, reboot the car and open EVCam.

APP=com.kooo.evcam
KEY=/data/data/$APP/files/adb/adbkey.pub

if ! /system/bin/pm path "$APP" >/dev/null 2>&1; then
    echo "APP_NOT_INSTALLED"
    exit 1
fi

/system/bin/pm grant "$APP" android.permission.READ_EXTERNAL_STORAGE 2>/dev/null
/system/bin/pm grant "$APP" android.permission.WRITE_EXTERNAL_STORAGE 2>/dev/null

/system/bin/am start -n "$APP/.MainActivity" >/dev/null 2>&1
/system/bin/sleep 12

if [ ! -s "$KEY" ]; then
    echo "NO_KEY"
    echo "Open EVCam manually, wait 10 seconds, then run this script again."
    exit 1
fi

echo >> /data/misc/adb/adb_keys
cat "$KEY" >> /data/misc/adb/adb_keys
echo >> /data/misc/adb/adb_keys

/system/bin/setprop persist.adb.tcp.port 5555
/system/bin/setprop service.adb.tcp.port 5555

echo "INSTALL_OK"
echo "REBOOT_NOW"
