#!/usr/bin/env bash
# Build EVCam/keystore/platform.jks from AOSP platform.pk8 + platform.x509.pem.
#
# Usage:
#   ./tools/make_platform_keystore.sh /path/to/aosp/keys
#
# The directory must contain:
#   platform.pk8
#   platform.x509.pem
#
# Output:
#   EVCam/keystore/platform.jks  (store/key password: android, alias: platform)
#
# After that, build the platform-signed APK:
#   cd EVCam && ./gradlew :app:assemblePlatformRelease
#
# The resulting APK:
#   app/build/outputs/apk/platform/release/app-platform-release.apk
#
# Install it on a test-keys car (uninstall old EVCam first). It declares
# sharedUserId=android.uid.shell, so it can run `su` directly and does NOT
# need the one-time ADB key authorization.

set -euo pipefail

KEYDIR="${1:-}"
if [ -z "$KEYDIR" ] || [ ! -f "$KEYDIR/platform.pk8" ] || [ ! -f "$KEYDIR/platform.x509.pem" ]; then
    echo "Usage: $0 <dir-with-platform.pk8-and-platform.x509.pem>"
    exit 2
fi

REPO="$(cd "$(dirname "$0")/.." && pwd)"
# 兼容两种布局：
#   1) 工作区根目录：REPO/EVCam 是 Android 工程
#   2) 当前仓库根目录：REPO 本身就是 Android 工程
if [ -d "$REPO/EVCam/app" ]; then
    PROJECT="$REPO/EVCam"
else
    PROJECT="$REPO"
fi
OUT="$PROJECT/keystore/platform.jks"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/keytool" ]; then
    KEYTOOL="$JAVA_HOME/bin/keytool"
else
    KEYTOOL="$(command -v keytool || true)"
fi
if [ -z "$KEYTOOL" ]; then
    echo "keytool not found. Set JAVA_HOME to a JDK 17+ installation."
    exit 1
fi

echo "== convert platform.pk8 =="
openssl pkcs8 -inform DER -nocrypt \
    -in "$KEYDIR/platform.pk8" -out "$TMP/platform.key"

echo "== build PKCS12 =="
openssl pkcs12 -export \
    -in "$KEYDIR/platform.x509.pem" \
    -inkey "$TMP/platform.key" \
    -name platform \
    -out "$TMP/platform.p12" \
    -password pass:android

echo "== convert to JKS =="
"$KEYTOOL" -importkeystore \
    -srckeystore "$TMP/platform.p12" -srcstoretype PKCS12 \
    -srcstorepass android -destkeystore "$OUT" \
    -deststorepass android -destkeypass android \
    -alias platform -noprompt

echo
echo "OK: $OUT"
echo "Now build: cd \"$PROJECT\" && ./gradlew :app:assemblePlatformRelease"
echo "Output: app/build/outputs/apk/platform/release/app-platform-release.apk"
