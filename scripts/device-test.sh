#!/usr/bin/env bash
# On-device test runner for a real phone (arm64-v8a, Android 8.0+ / API 26+).
# Needs one device visible in `adb devices` with USB debugging enabled.
#
#   scripts/device-test.sh                 # instrumented tests + shell tests on the device
#   SKIP_BUILD=1 scripts/device-test.sh    # reuse the APK in releases/
#
# What it does:
#   1. installs releases/ahura-mini-runtime-1.0.0-debug.apk and the androidTest APK
#   2. runs the instrumented tests (am instrument): runtime ready, BusyBox applets,
#      self-test, cancel/timeout, workspace boundary, agent tools, confirmation, WorkManager
#   3. pushes workspace/tests to the device and runs the three shell test suites with the
#      device's extracted BusyBox (libahura_busybox.so) inside `run-as com.ahura.miniruntime`
#   4. force-stops the app and checks that a file written to the workspace is still there
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
PKG="com.ahura.miniruntime"
TEST_PKG="$PKG.test"
ADB="${ADB:-adb}"
APK="releases/ahura-mini-runtime-1.0.0-debug.apk"
TEST_APK="app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
die() { echo "error: $*" >&2; exit 1; }

command -v "$ADB" >/dev/null || die "adb not found. Set ADB=/path/to/adb or add platform-tools to PATH."
devices="$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1}')"
[ -n "$devices" ] || die "No Android device found. Connect the phone with USB debugging on, then run 'adb devices'."
echo "Device: $("$ADB" shell getprop ro.product.model | tr -d '\r') (Android $("$ADB" shell getprop ro.build.version.release | tr -d '\r'), API $("$ADB" shell getprop ro.build.version.sdk | tr -d '\r'), $("$ADB" shell getprop ro.product.cpu.abi | tr -d '\r'))"
abi="$("$ADB" shell getprop ro.product.cpu.abi | tr -d '\r')"
case "$abi" in arm64*) ;; *) die "This APK is arm64-v8a only; device ABI is $abi." ;; esac

if [ "${SKIP_BUILD:-0}" != "1" ]; then
  if [ ! -f "$APK" ] || [ ! -f "$TEST_APK" ]; then
    export JAVA_HOME="${JAVA_HOME:-/tmp/tc/jdk}" ANDROID_HOME="${ANDROID_HOME:-/tmp/tc/sdk}"
    export PATH="$JAVA_HOME/bin:$PATH"
    ./gradlew --no-daemon --console=plain :app:assembleDebug :app:assembleDebugAndroidTest
    mkdir -p releases
    cp app/build/outputs/apk/debug/app-debug.apk "$APK"
  fi
fi
[ -f "$APK" ] || die "Missing $APK"
[ -f "$TEST_APK" ] || die "Missing $TEST_APK (run ./gradlew :app:assembleDebugAndroidTest)"

echo "== 1. Install"
"$ADB" install -r -t "$APK"
"$ADB" install -r -t "$TEST_APK"

echo "== 2. Instrumented tests"
"$ADB" shell am instrument -w -e reportSdk 35 "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" | tee /tmp/ahura-instrumented.txt
grep -q "^OK (" /tmp/ahura-instrumented.txt || die "Instrumented tests failed (see output above)."

echo "== 3. Shell tests on the device"
# nativeLibraryDir of the installed app (where Android extracted libahura_busybox.so).
LIBDIR=""
for dir in $("$ADB" shell "ls -d /data/app/*/$PKG-*/lib/arm64 2>/dev/null" | tr -d '\r'); do
  LIBDIR="$dir"
  break
done
if [ -z "$LIBDIR" ]; then
  code_path="$("$ADB" shell "dumpsys package $PKG | grep -m1 'codePath=' | tr -d '\r' | sed 's/.*codePath=//; s/ *$//'")"
  [ -n "$code_path" ] && LIBDIR="$code_path/lib/arm64"
fi
[ -n "$LIBDIR" ] || die "Could not find the app's native library directory."
BB="$LIBDIR/libahura_busybox.so"
echo "BusyBox on device: $BB"
"$ADB" shell "run-as $PKG sh -c 'test -x $BB && echo executable || echo NOT-executable'" | tr -d '\r'

"$ADB" shell "rm -rf /data/local/tmp/ahura-tests && mkdir -p /data/local/tmp/ahura-tests"
"$ADB" push workspace/tests/. /data/local/tmp/ahura-tests/ >/dev/null
"$ADB" shell "chmod -R a+rX /data/local/tmp/ahura-tests"
"$ADB" shell "run-as $PKG sh -c 'rm -rf files/ahura-tests && mkdir -p files/ahura-tests && cp /data/local/tmp/ahura-tests/* files/ahura-tests/'"

WS="/data/data/$PKG/files/workspace"
TESTWS="$WS/shell-tests"
shell_status=0
for t in test_shell.sh test_filesystem.sh test_executor.sh; do
  echo "-- $t"
  "$ADB" shell "run-as $PKG env AHURA_BUSYBOX=$BB AHURA_WORKSPACE=$TESTWS sh files/ahura-tests/$t" | tr -d '\r' || shell_status=1
done
echo "Shell test exit status: $shell_status"

echo "== 4. Persistence across app restart"
"$ADB" shell "run-as $PKG mkdir -p files/workspace/persist-check" >/dev/null
marker="keep-$(date +%s).txt"
"$ADB" shell "run-as $PKG sh -c 'echo kept > files/workspace/persist-check/$marker'"
"$ADB" shell "am force-stop $PKG"
sleep 1
"$ADB" shell "run-as $PKG sh -c 'cat files/workspace/persist-check/$marker'" | tr -d '\r' | grep -qx "kept" \
  && echo "PASS: workspace file survived force-stop" || { echo "FAIL: workspace file missing after force-stop"; shell_status=1; }
"$ADB" shell "run-as $PKG sh -c 'rm -rf files/workspace/persist-check files/ahura-tests $TESTWS'" >/dev/null 2>&1 || true
"$ADB" shell "rm -rf /data/local/tmp/ahura-tests" >/dev/null 2>&1 || true

[ "$shell_status" -eq 0 ] || die "On-device shell tests failed."
echo
echo "All on-device checks passed."
