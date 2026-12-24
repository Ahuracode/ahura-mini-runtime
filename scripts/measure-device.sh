#!/usr/bin/env bash
# Measures the runtime on a real phone and prints a small report (and saves it to
# runtime/out/device-measurements.txt on the host).
#
#   scripts/measure-device.sh
#
# Needs: one device in `adb devices`, the debug APK installed
# (scripts/device-test.sh installs it; or: adb install -r -t releases/ahura-mini-runtime-1.0.0-debug.apk).
#
# Measured:
#   - APK file size on the host
#   - installed size: APK + extracted native libs + app data (dumpsys package, du)
#   - BusyBox binary size and sha256 on the device
#   - idle RAM (PSS) of the app process after a fresh start
#   - RAM (PSS) while a command is running (busybox sh + sleep in the app's process tree)
#   - shell startup time: "sh -c true" in a loop (measured by the device clock)
# Nothing here is guessed: every number comes from the device.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
PKG="com.ahura.miniruntime"
ADB="${ADB:-adb}"
APK="releases/ahura-mini-runtime-1.0.0-debug.apk"
OUT="runtime/out/device-measurements.txt"
die() { echo "error: $*" >&2; exit 1; }

command -v "$ADB" >/dev/null || die "adb not found."
devices="$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1}')"
[ -n "$devices" ] || die "No Android device found."
"$ADB" shell pm path "$PKG" >/dev/null 2>&1 || die "$PKG is not installed. Run scripts/device-test.sh or adb install -r -t $APK first."

"$ADB" logcat -c || true
mkdir -p "$(dirname "$OUT")"
{
  echo "Ahura Mini Runtime - on-device measurements"
  echo "date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "device: $("$ADB" shell getprop ro.product.manufacturer | tr -d '\r') $("$ADB" shell getprop ro.product.model | tr -d '\r')"
  echo "android: $("$ADB" shell getprop ro.build.version.release | tr -d '\r') (API $("$ADB" shell getprop ro.build.version.sdk | tr -d '\r'))"
  echo "abi: $("$ADB" shell getprop ro.product.cpu.abi | tr -d '\r')"
  echo "memory: $("$ADB" shell cat /proc/meminfo | grep MemTotal | tr -d '\r')"
  echo

  echo "== 1. APK size (host file)"
  if [ -f "$APK" ]; then
    echo "apk: $APK  $(stat -c %s "$APK") bytes  sha256 $(sha256sum "$APK" | cut -d' ' -f1)"
  else
    echo "apk: $APK not found on host"
  fi
  echo "installed apk path: $("$ADB" shell pm path "$PKG" | tr -d '\r' | head -1)"
  echo

  echo "== 2. Installed size"
  echo "-- dumpsys package (codePath, dataDir, sizes)"
  "$ADB" shell "dumpsys package $PKG | grep -E 'codePath=|resourcePath=|dataDir=|primaryCpuAbi=|versionName=|minSdk=|targetSdk=|lastUpdateTime=' | tr -d '\r'" || true
  echo "-- app directory sizes (run-as du -sk)"
  "$ADB" shell "run-as $PKG sh -c 'du -sk . 2>/dev/null; du -sk files 2>/dev/null; du -sk files/workspace 2>/dev/null'" | tr -d '\r' || true
  LIBDIR="$( "$ADB" shell "dumpsys package $PKG | grep -m1 'codePath=' | tr -d '\r' | sed 's/.*codePath=//; s/ *$//'")"
  code_path="$( "$ADB" shell "dumpsys package $PKG | grep -m1 'codePath=' | tr -d '\r' | sed 's/.*codePath=//; s/ *$//'")"
  CODE_DIR="$(dirname "$("$ADB" shell "dumpsys package $PKG | grep -m1 'codePath=' | tr -d '\r' | sed 's/.*codePath=//; s/ *$//'")")"
  echo "-- installed files"
  "$ADB" shell "ls -l $CODE_DIR" | tr -d '\r' | awk '{print $5, $8}' || true
  "$ADB" shell "ls -l $CODE_DIR/lib/arm64 2>/dev/null" | tr -d '\r' | awk '{print $5, $8}' || true
  BB="$CODE_DIR/lib/arm64/libahura_busybox.so"
  echo "-- BusyBox on device"
  "$ADB" shell "run-as $PKG sh -c 'stat -c \"%s %n\" $BB; sha256sum $BB 2>/dev/null || true'" | tr -d '\r' || true
  echo

  echo "== 3. Idle RAM (fresh start, no command running)"
  "$ADB" shell "am force-stop $PKG"
  sleep 1
  "$ADB" shell "am start -n $PKG/.MainActivity" >/dev/null
  sleep 4
  PID="$("$ADB" shell "pidof $PKG" | tr -d '\r' | awk '{print $1}')"
  echo "pid: $PID"
  "$ADB" shell "dumpsys meminfo $PKG | grep -E 'TOTAL PSS|TOTAL RSS|Native Heap|Dalvik Heap|App Summary' -A 8 | head -14" | tr -d '\r' || true
  echo "-- summary line"
  "$ADB" shell "dumpsys meminfo $PKG | grep -A 9 'App Summary'" | tr -d '\r' || true
  echo

  echo "== 4. In-app numbers: shell startup, RAM idle, RAM while a command runs"
  echo "-- runs RuntimeInstrumentedTest#measureShellStartupAndRam inside the app process"
  "$ADB" logcat -c || true
  "$ADB" shell am instrument -w -e class "$PKG.RuntimeInstrumentedTest#measureShellStartupAndRam" "$PKG.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | grep -E "^OK|FAILURES|Tests run" || true
  echo "-- logcat AhuraMeasure (measured inside the app process)"
  "$ADB" logcat -d -s AhuraMeasure:* | tr -d '\r' | grep AhuraMeasure | tail -5 || true
  echo "-- where: shell_startup_avg_ms = average of 20 x executor.executeShell(\"true\", workspace, 5000)"
  echo "         idle_pss_kb     = app PSS (Debug.getMemoryInfo) before the command"
  echo "         busy_pss_kb     = app PSS (+ child processes) while sh runs 'sleep 3'"
  echo

  echo "== 5. UI process RAM check (dumpsys meminfo)"
  "$ADB" shell "am force-stop $PKG"
  sleep 1
  "$ADB" shell "am start -n $PKG/.MainActivity" >/dev/null
  sleep 4
  echo "-- after opening the app (idle):"
  "$ADB" shell "dumpsys meminfo $PKG | grep -E 'TOTAL PSS|TOTAL RSS' | head -2" | tr -d '\r' || true
  echo "-- to see RAM while a command runs: open the app, type 'sleep 20' into the command field,"
  echo "   press Run, then on the host run:  adb shell dumpsys meminfo $PKG | grep 'TOTAL PSS'"
  echo

  echo "== 6. Shell startup outside the app (adb shell + run-as, includes that overhead)"
  echo "-- 200 x '$BB sh -c true' measured by the device clock"
  "$ADB" shell "run-as $PKG sh -c 'start=\$(date +%s%N); i=0; while [ \$i -lt 200 ]; do $BB sh -c true; i=\$((i+1)); done; end=\$(date +%s%N); echo \"200 runs: \$(( (end-start)/1000000 )) ms total, \$(( (end-start)/200000 )) us per run\"'" | tr -d '\r' || true
} | tee "$OUT"

echo
echo "Saved to $OUT"
