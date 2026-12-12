#!/usr/bin/env bash
# sim_replay_setup.sh - set up EVCam PC replay bench on a userdebug AVD.
#
# Usage:
#   SERIAL=emulator-5554 CAPTURE_DIR=captures/evs_20261211 ./tools/sim_replay_setup.sh
#
# What it does:
#   1. builds mock_evsource.arm64
#   2. temporarily replaces APK asset evs_camera_daemon with mock (bench-only)
#   3. builds/installs app-standard-debug
#   4. pushes real frames + starts app (app auto-starts mock)
#   5. sets first_launch/permissions/appops so the preview opens directly
#
# It restores the APK asset before exiting. Do not run on a real car.
set -euo pipefail

SERIAL="${SERIAL:-emulator-5554}"
CAPTURE_DIR="${CAPTURE_DIR:-captures/evs_20261211}"
APK="app/build/outputs/apk/standard/debug/app-standard-debug.apk"
ASSET="app/src/main/assets/evs_hook/evs_camera_daemon"
MOCK="avm_probe/mock_evsource.arm64"
TMP="/tmp/evcam_sim_$$"

if [[ "$SERIAL" != emulator-* ]]; then
  echo "refusing to run on non-emulator serial: $SERIAL" >&2
  exit 2
fi

cleanup() {
  if [[ -f "$TMP/asset.orig" ]]; then
    cp "$TMP/asset.orig" "$ASSET"
  fi
  rm -rf "$TMP"
}
trap cleanup EXIT

mkdir -p "$TMP"

echo "== build mock =="
bash avm_probe/build_mock_evsource.sh arm64

echo "== temporary bench asset =="
cp "$ASSET" "$TMP/asset.orig"
cp "$MOCK" "$ASSET"
chmod 755 "$ASSET"

echo "== build debug =="
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew :app:assembleStandardDebug --console=plain

echo "== install =="
if ! adb -s "$SERIAL" install -r "$APK"; then
  echo "install failed; uninstall and retry"
  adb -s "$SERIAL" uninstall com.kooo.evcam || true
  adb -s "$SERIAL" install "$APK"
fi

echo "== push frames/mock =="
adb -s "$SERIAL" push "$MOCK" /data/local/tmp/mock_evsource >/dev/null
adb -s "$SERIAL" push "$CAPTURE_DIR" /data/local/tmp/capture >/dev/null
adb -s "$SERIAL" shell 'chmod 755 /data/local/tmp/mock_evsource'

echo "== app data =="
adb -s "$SERIAL" shell am force-stop com.kooo.evcam
adb -s "$SERIAL" shell run-as com.kooo.evcam mkdir -p files/capture shared_prefs
adb -s "$SERIAL" shell run-as com.kooo.evcam cp /data/local/tmp/mock_evsource files/evs_camera_daemon
adb -s "$SERIAL" shell run-as com.kooo.evcam chmod 700 files/evs_camera_daemon
adb -s "$SERIAL" shell 'run-as com.kooo.evcam sh -c "cp /data/local/tmp/capture/*.raw files/capture/"' || true

cat > "$TMP/app_settings.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="pin_shortcut_requested" value="true" />
    <boolean name="first_launch" value="false" />
</map>
XML
cat > "$TMP/evs_daemon.xml" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="daemon_version">v113-10fps</string>
</map>
XML
adb -s "$SERIAL" push "$TMP/app_settings.xml" /data/local/tmp/app_settings.xml >/dev/null
adb -s "$SERIAL" push "$TMP/evs_daemon.xml" /data/local/tmp/evs_daemon.xml >/dev/null
adb -s "$SERIAL" shell run-as com.kooo.evcam cp /data/local/tmp/app_settings.xml shared_prefs/app_settings.xml
adb -s "$SERIAL" shell run-as com.kooo.evcam cp /data/local/tmp/evs_daemon.xml shared_prefs/evs_daemon.xml

echo "== permissions =="
for p in CAMERA RECORD_AUDIO POST_NOTIFICATIONS ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION; do
  adb -s "$SERIAL" shell "pm grant com.kooo.evcam android.permission.$p" 2>/dev/null || true
done
adb -s "$SERIAL" shell appops set com.kooo.evcam MANAGE_EXTERNAL_STORAGE allow 2>/dev/null || true

echo "== start app =="
adb -s "$SERIAL" logcat -c
adb -s "$SERIAL" shell am start -n com.kooo.evcam/.MainActivity
for i in $(seq 1 30); do
  if adb -s "$SERIAL" logcat -d -s EvsRawClient:V | grep -q "connected to @evcam_evs"; then
    echo "OK: app connected to @evcam_evs"
    exit 0
  fi
  sleep 1
done
echo "WARN: no connection log after 30s; check logcat -s EvsCaptureStarter:V MockEvSource:V" >&2
exit 1
