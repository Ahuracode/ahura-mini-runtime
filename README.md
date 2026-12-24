# Ahura Mini Runtime

Minimal Android native runtime for the Pi agent: no Termux, no root, no PRoot, no QEMU,
no Docker, no full Linux distribution.

A small Android app (`com.ahura.miniruntime`, minSdk 26, targetSdk 35, arm64-v8a) with a
real on-device command runtime: BusyBox ash + 33 applets, built with the Android NDK,
executed straight from the APK's native library directory, and controlled through a
Kotlin API that an AI agent can call without any terminal UI.

- **APK (debug, signed, installable):** [`releases/ahura-mini-runtime-1.0.0-debug.apk`](releases/ahura-mini-runtime-1.0.0-debug.apk) — 2,483,703 bytes
- **APK (release, R8, signed with the debug key):** [`releases/ahura-mini-runtime-1.0.0-release.apk`](releases/ahura-mini-runtime-1.0.0-release.apk) — 358,083 bytes
- **BusyBox ARM64:** 174,048 bytes (stripped), inside the APK as `lib/arm64-v8a/libahura_busybox.so`
- **Target device:** Galaxy A31 (Android 11, arm64-v8a, 4 GB RAM); works on any arm64 Android 8.0+ phone

> Honest status: all host checks pass (140 shell checks, 54 JVM unit tests, APK builds and
> verifies). The app was **not** installed on a real phone here, because no Android device
> or emulator was available in this environment. On-device items (install, exec from
> `nativeLibraryDir`, RAM, shell startup, foreground service, WorkManager) have
> instrumentation tests and scripts ready — see [docs/TESTING.md](docs/TESTING.md) and
> [docs/MEASUREMENTS.md](docs/MEASUREMENTS.md). List of limitations:
> [docs/LIMITATIONS.md](docs/LIMITATIONS.md).

## Use it from an agent (Kotlin API)

```kotlin
val runtime: RuntimeExecutor = RuntimeManager.executorForAgent(context) // or any BusyBoxExecutor

val result = runtime.executeShell(
    script = "ls -la && pwd",
    workingDirectory = workspace,   // /data/data/com.ahura.miniruntime/files/workspace
    timeout = 10000,
)
println(result.stdout)
```

`RuntimeExecutor` is the whole contract:

```kotlin
interface RuntimeExecutor {
    fun execute(command: List<String>, workingDirectory: String?, environment: Map<String, String>?, timeout: Long): ExecutionResult
    fun executeShell(script: String, workingDirectory: String?, timeout: Long): ExecutionResult
    fun cancel(processId: Int)
}

data class ExecutionResult(val stdout: String, val stderr: String, val exitCode: Int, val duration: Long, val success: Boolean)
```

Streaming (`executeShellStreaming` / `executeStreaming` with an `ExecutionListener` and an
`ExecutionHandle` that has `cancel()` / `await()` / `processId`) is part of the same
interface. A command runs as `busybox <argv...>` for `execute(listOf(...))` and as
`sh -c <script>` for `executeShell(...)`.

The agent layer (`agent/`) exposes Pi-style tools on top of the guarded executor:
`bash`, `read`, `write`, `edit`, `ls`, `grep`, `find`. Example:

```kotlin
val manager = RuntimeManager.get(context)
val out = manager.agent.callTool("bash", mapOf("command" to "echo Ahura; pwd"))
println(out.text)
```

Safety on the guarded path (`GuardedRuntimeExecutor`, used by UI, agent and background
work):

- every command has a timeout (default 30 s, maximum 10 min), a script length limit (32 KiB)
  and an output cap (256 KiB per stream, marker `[ahura: output truncated]`)
- output is streamed; cancel kills the whole process group (`setsid` + `kill(-pid)`)
- destructive commands (`rm -rf`, `rm` with wildcards, `chmod -R`, `find -delete/-exec`,
  `xargs rm`, `kill`, `mount`, `dd`, ...), paths outside the workspace and `..` ask the
  user for confirmation (UI `AlertDialog`); without a handler (background work) they are
  refused with exit code 126
- every command is logged as JSON lines to `workspace/.ahura/logs/commands.log` (rotated at
  256 KB) with source, cwd, exit code, duration, sizes, truncation and confirmation flags
- at most 4 commands run at the same time

Exit codes: `124` timeout, `126` not run / refused / spawn failure, `127` unknown applet,
`130` (or the signal code) for a cancelled command.

## Is Pi embedded?

No. Pi (`https://github.com/Ahuracode/pi`, studied at commit `19a8124`) is a
TypeScript/ESM program for Node.js ≥ 22.19 or Bun, and its single-file builds are made
with `bun build --compile`. This runtime ships **no** JavaScript engine and **no** Node/Bun,
so Pi cannot run here. What is here instead:

- `AgentBackend` — a small interface the app talks to (`id`, `isAvailable()`, `tools`,
  `systemPrompt()`, `runTurn(...)` with event callbacks), so Pi or another agent can be
  plugged in without touching the executor or the UI
- `UnavailableAgentBackend("pi", ...)` — the current backend: it reports honestly that no
  model runtime is embedded, with the reason
- `PiCompatibility` — the facts from the Pi source (repo, studied commit, runtime
  requirements, why it cannot be embedded)
- `AgentRuntime` — Pi-compatible tools and conventions: `bash` takes `command` and
  `timeout` in seconds and returns `"Command exited with code N"`, output is tail-truncated
  to 2000 lines / 50 KB and the full output is saved under `.ahura/tool-output/`, `read`
  returns continuation notes, `write` returns `Successfully wrote to <path>`, `edit` returns
  `Successfully replaced N block(s) in <path>.` Details: [docs/PI_COMPATIBILITY.md](docs/PI_COMPATIBILITY.md).

## What is inside

```
app/                 Android app: MainActivity (status, command box, Run/Cancel/Self-test,
                     confirmation dialog, background task), RuntimeManager, ModuleManager,
                     RuntimeTaskService (foreground service), RuntimeJobWorker (WorkManager)
executor/            RuntimeExecutor, BusyBoxExecutor, ProcessManager, EnvironmentManager,
                     CommandPolicy, CommandLogger, GuardedRuntimeExecutor, RuntimeSelfTest
agent/               Workspace (confined file tools), AgentRuntime (Pi-style tools),
                     AgentBackend (agent seam + UnavailableAgentBackend)
native/src/          ahura_proc.c: JNI fork/setsid/exec with pipes, wait, kill process group
runtime/busybox/     BusyBox 1.36.1 config fragment + applet list (source of truth)
runtime/config/      applets.txt, runtime-defaults.json
runtime/modules/     design-only manifests for optional Python, Git, Curl, SQLite, Compiler
runtime/shell/       AGENTS.md copied into the workspace
workspace/tests/     shell test suites (run on host BusyBox and on the device)
scripts/             build-busybox.sh, build-runtime.sh, build-apk.sh, test-host.sh,
                     device-test.sh, measure-device.sh
docs/                ARCHITECTURE, PI_COMPATIBILITY, MODULES, TESTING, MEASUREMENTS, LIMITATIONS
releases/            built APKs
```

Runtime directory layout on the phone:

```
/data/app/.../lib/arm64/libahura_busybox.so   BusyBox (extracted by Android from the APK)
/data/app/.../lib/arm64/libahura_proc.so      JNI spawn helper
/data/data/com.ahura.miniruntime/files/workspace/   workspace = HOME = default cwd
    .bin/<applet> -> libahura_busybox.so      applet links created at start
    .tmp/  .ahura/logs/commands.log  .ahura/tool-output/  .ahura/jobs/
```

## W^X and Android rules that shape the design

- BusyBox and the JNI helper are shipped only as `lib*.so` in `jniLibs/arm64-v8a` and
  extracted by Android to the read-only `nativeLibraryDir` (`extractNativeLibs=true`,
  legacy packaging). Nothing is ever executed from `filesDir`, the workspace or assets.
  Android 10+ forbids executing files from writable app-home directories; this design
  follows that rule instead of working around it.
- The shell is invoked through `argv[0]` dispatch: the same `libahura_busybox.so` behaves
  as `busybox`, `sh` or an applet, depending on the name it is called by (native `spawn`
  sets `argv[0]`; `.bin/<applet>` symlinks cover shell-level calls).
- Both native libraries are Bionic-only PIE binaries built with
  `-Wl,-z,max-page-size=16384` (16 KB page compatible, required for Android 15+ devices).
- targetSdk is 35; nothing here lowers it to dodge restrictions.
- No `INTERNET` permission is requested. No root, no PRoot, no VM, no downloaded binaries.

## Build from source

Requirements: JDK 17, Android SDK with `platforms;android-35` and `build-tools;35.0.0`,
Android NDK r27+ (r28c tested), `curl`, `unzip`, `bzip2`, `make`, and a host C compiler for
the host tests. Gradle 8.9 comes through the wrapper.

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_NDK_HOME=/path/to/android-ndk-r28c

scripts/build-runtime.sh     # builds BusyBox 1.36.1 (NDK) + libahura_proc.so, stages assets (~5 min first time)
scripts/test-host.sh         # host BusyBox, host JNI helper, 140 shell checks, 54 JVM tests
scripts/build-apk.sh         # builds debug + release APKs, copies them to releases/, checks them
```

The first `build-busybox.sh` run downloads `busybox-1.36.1.tar.bz2` from busybox.net into
`runtime/.cache/` (set `BUSYBOX_TARBALL` to use a local copy). Results of the last build
are in `runtime/out/arm64-v8a/` (`runtime-report.json`, ELF program headers, dynamic
section, version symbols).

## Measured here (host + build outputs)

| Item | Value | How |
|---|---|---|
| BusyBox ARM64, stripped | 174,048 bytes | `runtime/out/arm64-v8a/runtime-report.json` |
| JNI helper ARM64 | 11,072 bytes | same |
| Native code total | 185,120 bytes | same |
| Debug APK | 2,483,703 bytes (2.37 MiB) | `stat releases/ahura-mini-runtime-1.0.0-debug.apk` |
| Release APK (R8) | 358,083 bytes | `stat releases/ahura-mini-runtime-1.0.0-release.apk` |
| Shell checks (host BusyBox 1.36.1) | 140 passed, 0 failed | `scripts/test-host.sh` |
| JVM unit tests (JUnit 4) | 54 passed, 0 failed | `./gradlew :app:testDebugUnitTest` |
| Instrumented tests | written, compile into the test APK; **not run here** (no device) | `scripts/device-test.sh` |

Not measurable without the phone — do not trust any guess: installed size on the device,
idle RAM, RAM while a command runs, shell startup time on the real CPU, foreground
service and WorkManager behaviour. `scripts/measure-device.sh` measures all of them on the
device and writes `runtime/out/device-measurements.txt`. See
[docs/MEASUREMENTS.md](docs/MEASUREMENTS.md).

## Verify on your phone

```bash
adb devices                        # the Galaxy A31 must be listed
scripts/device-test.sh             # installs debug + test APK, runs instrumented tests and shell suites
scripts/measure-device.sh          # APK/installed size, BusyBox size, RAM idle/running, shell startup
```

Or install by hand: `adb install -r -t releases/ahura-mini-runtime-1.0.0-debug.apk`, open
the app, press **Self-test** (16 runtime checks), type a command and press **Run**.

## Limitations (short list, full list in docs/LIMITATIONS.md)

- The shell is **not a security sandbox**: it runs with the app's own UID. `CommandPolicy`
  is a text check that asks the user about risky commands; it cannot stop an obfuscated
  command from reading world-readable files.
- The Pi agent is not embedded (no JS runtime). The model provider is the app's job.
- No `/bin/sh`, no shebangs: run scripts as `sh script.sh`.
- 33 applets only: no `tr`, `cut`, `awk` extensions beyond BusyBox, no Git/Python/curl/
  compiler/SQLite in the core (design-only module manifests exist).
- Shell features that are off: fractional `sleep 0.1`, `readlink -f`, `xargs -0`,
  `find -not` (use `!`), no `total` line in `ls -l`.
- Foreground service and WorkManager follow Android rules: the OS may stop background work
  at any time; there is no promise of perpetual execution. WorkManager needs Google Play
  services or the bundled `androidx.work` initializer (included).
- APKs in `releases/` are signed with the Android debug key — installable, not for store
  distribution.

## License

Our code is MIT (see [LICENSE](LICENSE)). BusyBox is GPL-2.0; its license and source
obligations are described in [NOTICE](NOTICE).
