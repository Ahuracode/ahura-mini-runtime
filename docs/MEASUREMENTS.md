# Measurements

Nothing in this file is estimated. Each number is either measured in this build
environment or marked **not measured** with the reason.

## Measured here (Linux x86_64 build host, no phone)

| Item | Value | Source |
|---|---|---|
| BusyBox 1.36.1, arm64-v8a, stripped | **174,048 bytes** | `runtime/out/arm64-v8a/runtime-report.json` |
| BusyBox sha256 | `48279098f1166b35f67746eb96c2393b102502f48d5590411db690c926200d41` | same |
| JNI helper `libahura_proc.so`, arm64-v8a | **11,072 bytes** | same |
| Native code total | **185,120 bytes** | same |
| BusyBox applets | 33 entries in `applets.txt` (32 listed by `--list` + `busybox` meta) | `runtime/config/applets.txt` |
| Debug APK | **2,483,703 bytes** (2.37 MiB) | `releases/ahura-mini-runtime-1.0.0-debug.apk` |
| Release APK (R8 + resource shrink, debug key) | **358,083 bytes** | `releases/ahura-mini-runtime-1.0.0-release.apk` |
| Native libs inside the APK (uncompressed) | 185,120 bytes (`lib/arm64-v8a/libahura_busybox.so` 174,048 + `libahura_proc.so` 11,072) | `unzip -lv` |
| Debug APK classes.dex | 5,799,336 bytes uncompressed (debug, no shrinking; 5 dex files) | `unzip -lv` |
| Release APK classes.dex | 497,104 bytes uncompressed (1 dex, R8) | `unzip -lv` |
| Host BusyBox (same config, x86_64, for tests) | 182,384 bytes | `runtime/out/host/busybox` |
| Host JNI helper | 17,056 bytes | `native/host/build/libahura_proc.so` |
| Shell checks on host BusyBox | 140 passed, 0 failed | `scripts/test-host.sh` |
| JVM unit tests | 54 passed, 0 failed | `./gradlew :app:testDebugUnitTest` |
| Instrumented test count | 11 tests (compile OK, not executed) | `app/src/androidTest/.../RuntimeInstrumentedTest.kt` |

APK properties checked with `aapt2`, `apksigner`, `zipalign` (build-tools 35.0.0):

- `package: name='com.ahura.miniruntime' versionCode='1' versionName='1.0.0'`
- `minSdkVersion 26`, `targetSdkVersion 35`, `native-code: 'arm64-v8a'`
- `extractNativeLibs=true` in the merged manifest; `useLegacyPackaging=true`
- `zipalign -c -P 16 4` passes (16 KB page alignment for uncompressed data)
- `apksigner verify`: v2 scheme OK (debug key)
- permissions: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`,
  `POST_NOTIFICATIONS`, `WAKE_LOCK`, `ACCESS_NETWORK_STATE` (WorkManager),
  `RECEIVE_BOOT_COMPLETED` (WorkManager), `com.ahura.miniruntime.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`
  (androidx) — **no `INTERNET`**

To reproduce on any machine with the toolchain:

```bash
stat -c %s releases/*.apk runtime/out/arm64-v8a/busybox app/src/main/jniLibs/arm64-v8a/*
unzip -lv releases/ahura-mini-runtime-1.0.0-debug.apk | grep -E 'lib/|classes'
$ANDROID_HOME/build-tools/35.0.0/aapt2 dump badging releases/ahura-mini-runtime-1.0.0-debug.apk
$ANDROID_HOME/build-tools/35.0.0/apksigner verify --verbose releases/ahura-mini-runtime-1.0.0-debug.apk
```

## Not measured here — needs the real phone

The build environment has no Android device, no emulator and no KVM, so these numbers
**do not exist yet**. Do not treat any guess as data. `scripts/measure-device.sh` produces
all of them on the phone and writes `runtime/out/device-measurements.txt`.

| Item | How `measure-device.sh` gets it |
|---|---|
| Installed size | `dumpsys package com.ahura.miniruntime` (codePath, dataDir), `ls -l` of the installed dir and `lib/arm64`, `du -sk` under `run-as` for `files/` and `files/workspace`; note the APK stays in `/data/app/...` and the two libs are extracted (~185 KB separately) plus app data (workspace ~few KB) |
| Idle RAM | `RuntimeInstrumentedTest#measureShellStartupAndRam`: `Debug.getMemoryInfo().totalPss` inside the app before any command; also `dumpsys meminfo com.ahura.miniruntime` after opening the app |
| RAM while a command runs | same test: PSS while `sh` runs `sleep 3`; also `dumpsys meminfo` in the UI while a `sleep 20` command runs |
| Shell startup time | same test: average of 20 × `executor.executeShell("true", workspace, 5000)` measured with `System.nanoTime()` inside the app; plus a separate `run-as` loop of 200 × `libahura_busybox.so sh -c true` on the device clock (that one includes `adb`-side process overhead and is labelled as such) |
| APK size on device | `ls -l /data/app/.../base.apk` via the `pm path` result |
| BusyBox on device | `stat -c %s` and `sha256sum` of `libahura_busybox.so` in the app's `lib/arm64` (must equal 174,048 bytes and the sha256 above) |

Expected (not measured): installed APK size ≈ APK size; extraction adds the 185,120 bytes
of native libs; workspace starts at about the size of `AGENTS.md` plus `.bin` symlinks.
Those are expectations from how Android installs APKs, not measurements.

Run on the phone:

```bash
scripts/device-test.sh        # installs the debug APK + androidTest APK
scripts/measure-device.sh     # writes runtime/out/device-measurements.txt
```

For the Galaxy A31 (Android 11, 4 GB RAM, arm64-v8a) the debug APK is the one to measure;
the release APK has the same native libs and a much smaller dex, so its file size is 358,083
bytes and everything else (installed size, RAM, startup) should be essentially the same.
