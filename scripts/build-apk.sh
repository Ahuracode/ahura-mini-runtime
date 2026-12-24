#!/usr/bin/env bash
# Build the debug and release APKs and copy them into releases/.
#
# Environment: JAVA_HOME (JDK 17), ANDROID_HOME (SDK with platforms;android-35 and
# build-tools;35.0.0). The native libraries in app/src/main/jniLibs come from
# scripts/build-runtime.sh; run that first if you change BusyBox or native/src.
#
#   scripts/build-apk.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
die() { echo "error: $*" >&2; exit 1; }

[ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ] || die "Set JAVA_HOME to JDK 17."
ANDROID_HOME="${ANDROID_HOME:-/tmp/tc/sdk}"
[ -d "$ANDROID_HOME" ] || die "Set ANDROID_HOME to your Android SDK."
export ANDROID_HOME
export PATH="$JAVA_HOME/bin:$PATH"
BT="$ANDROID_HOME/build-tools/35.0.0"
[ -x "$BT/aapt2" ] || die "build-tools;35.0.0 not found in $ANDROID_HOME"

[ -f app/src/main/jniLibs/arm64-v8a/libahura_busybox.so ] || die "Run scripts/build-runtime.sh first (BusyBox missing)."
[ -f app/src/main/jniLibs/arm64-v8a/libahura_proc.so ] || die "Run scripts/build-runtime.sh first (JNI helper missing)."

./gradlew --no-daemon --console=plain :app:assembleDebug :app:assembleRelease "$@"

mkdir -p releases
DEBUG_APK="releases/ahura-mini-runtime-1.0.0-debug.apk"
RELEASE_APK="releases/ahura-mini-runtime-1.0.0-release.apk"
cp app/build/outputs/apk/debug/app-debug.apk "$DEBUG_APK"
cp app/build/outputs/apk/release/app-release.apk "$RELEASE_APK"

for apk in "$DEBUG_APK" "$RELEASE_APK"; do
  echo
  echo "== $apk"
  echo "   size:   $(stat -c %s "$apk") bytes"
  echo "   sha256: $(sha256sum "$apk" | cut -d' ' -f1)"
  "$BT/aapt2" dump badging "$apk" | grep -E "^package:|^sdkVersion|^targetSdkVersion|^native-code" || true
  "$BT/zipalign" -c -P 16 4 "$apk" && echo "   zipalign -P 16: OK"
  "$BT/apksigner" verify "$apk" && echo "   signature: OK (debug key)" || echo "   signature: FAILED"
  echo "   contents:"
  unzip -l "$apk" | grep -E "lib/arm64-v8a/|classes.*\.dex$|resources\.arsc$" | awk '{printf "     %9s  %s\n", $1, $4}'
done

echo
echo "Done. APKs are in releases/."
