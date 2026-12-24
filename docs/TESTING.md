# Testing

Three layers. The first two run here without a phone; the third needs the Galaxy A31 (or
any arm64 Android 8.0+ phone) with USB debugging.

## 1. Shell tests (host BusyBox, same config as the device build)

`workspace/tests/` contains POSIX shell suites that run with the exact BusyBox config that
is shipped (host binary built from `runtime/busybox/config.fragment`):

| File | Checks | What it covers |
|---|---|---|
| `test_shell.sh` | 60 | ash: echo, printf, quotes, variables, arithmetic, functions, `[`/`test`, loops, pipelines, redirection, globs, `$?`, `sed`, `awk`, `grep` (incl. `-C`), `sort`, `uniq`, `wc`, `head`, `tail`, `date`, `tar`, `gzip`, `xargs`, `find` (`!`, `-type`, `-maxdepth`), `sleep`, `.bin` symlinks (each applet invoked through a symlink) |
| `test_filesystem.sh` | 54 | `ls`, `cp`, `mv`, `rm`, `mkdir`, `rmdir`, `ln`, `touch`, `chmod`, `readlink`, `du`, `df`, `ps`, nested folders, symlinks, spaces in names, permissions |
| `test_executor.sh` | 26 | Semantics the executor relies on: stdin is `/dev/null` (commands that read stdin get EOF at once), `exit N`, stderr separate from stdout, `sh -c` argument handling, signals in pipelines, background jobs, `pwd` inside the cwd |

Run:

```bash
scripts/test-host.sh                                       # builds host BusyBox + host JNI, runs all + JVM tests
AHURA_BUSYBOX=$PWD/runtime/out/host/busybox bash workspace/tests/run-all.sh   # shell suites only
```

Last run here: **140 passed, 0 failed**.

## 2. JVM unit tests (`./gradlew :app:testDebugUnitTest`)

54 JUnit 4 tests, running the real `executor/` and `agent/` code against the host-built
`libahura_proc.so` (the same `native/src/ahura_proc.c`) and the host BusyBox:

| File | Tests | What it covers |
|---|---|---|
| `ExecutorHostTest.kt` | 16 | `busybox --list`, `ls -la`, `pwd`, `sh -c echo`, mkdir/cd/touch, `find`, stdout/stderr separation, clean environment + extras, sequential and concurrent commands, streaming listener ordering (output before finish), cancel kills the process group including a background child, timeout → 124, output cap with marker (`[ahura: output truncated]`, valid UTF-8, ≤ 256 KiB), unknown applet → 127, empty/NUL commands refused, cwd outside workspace refused, concurrency limit, `cancel(unknown)` returns false, `.bin` links point to BusyBox, `RuntimeSelfTest` passes |
| `GuardedExecutorTest.kt` | 10 | default/max timeout, oversized script refused, destructive `rm -rf` refused without handler (126), denied (126) and approved (runs), outside path needs confirmation, every command logged, streaming is guarded too, cancel reaches the delegate |
| `CommandPolicyTest.kt` | 6 | normal workspace commands allowed; `rm -rf`, `rm *.txt`, `chmod -R`, `find -delete`, `xargs rm`, `kill`, `mount`; absolute paths outside, `..`, `~`, `.bin`, function definitions |
| `CommandLoggerTest.kt` | 4 | JSONL record fields, append, rotation at max size, redaction-free command text |
| `WorkspaceTest.kt` | 8 | resolve/escape, write/read/list, offset+limit and nextOffset, truncation at max lines and max bytes, single huge line, edit replace-exactly-once, ambiguity/missing oldText leaves the file unchanged, symlink escape blocked |
| `AgentRuntimeTest.kt` | 10 | tool names/order, `bash` Pi-style result (`Command exited with code N`), timeout error, tail truncation + saved full output, `read`/`write`/`edit` through tools, `ls`/`grep`/`find`, destructive command refused without confirmation and run with it, file tools refuse paths outside the workspace, unknown tool and bad arguments are errors, agent commands logged with source `agent` |

The tests get the host BusyBox via `-Dahura.host.busybox` and the native helper via
`-Dahura.native.library` (set in `app/build.gradle.kts`).

Last run here: **54 passed, 0 failed**.

## 3. On-device tests (`scripts/device-test.sh`)

Needs `adb devices` to list a phone with USB debugging enabled, arm64-v8a, Android 8.0+.

```bash
scripts/device-test.sh            # installs APKs, runs instrumentation + shell suites + restart check
SKIP_BUILD=1 scripts/device-test.sh
```

What it runs:

1. `adb install -r -t releases/ahura-mini-runtime-1.0.0-debug.apk` and the androidTest APK.
2. `am instrument` (`RuntimeInstrumentedTest`, 11 tests):
   - runtime ready; BusyBox lives in `nativeLibraryDir`, not in app data; `.bin` links
     exist; workspace exists; **no INTERNET permission**
   - `busybox --list` has the 32 required applets and at most 35 entries
   - required shell checks: `ls -la`, `pwd`, `sh -c echo`, mkdir/cd/touch, `echo > file && cat`,
     `find . -type f`, exit codes 9/127/126, cwd outside workspace refused
   - `RuntimeSelfTest` 16/16
   - workspace persistence across a fresh `EnvironmentManager`/`BusyBoxExecutor` (app restart)
   - agent tools (`write`/`read`/`edit`/`bash`/`grep`/`find`), escape path rejected, agent
     calls logged with source `agent`
   - destructive command: denied without confirmation (dir stays), runs after approval
   - WorkManager job runs and writes its result file (skipped with a message if the OS has
     not run it within 30 s)
   - optional modules present in the manifest list and none built in
   - `measureShellStartupAndRam`: shell startup average (20 × `sh -c true`) and PSS idle /
     while a command runs, logged as `AhuraMeasure` for `measure-device.sh`
3. The three shell suites from `workspace/tests/` are pushed to the device and run with the
   *device's* extracted `libahura_busybox.so` under `run-as com.ahura.miniruntime` (test
   files are copied into the app's files dir; `AHURA_BUSYBOX` = native lib path,
   `AHURA_WORKSPACE` = `files/workspace/shell-tests`).
4. Persistence check across `am force-stop`.

**Not run in this environment** (no device, no KVM): step 3 above is the one to watch —
executing a symlink from `workspace/.bin` to the native library, and `run-as`, depend on
the device's SELinux policy. If a `.bin` symlink cannot be executed on a specific device,
the native `spawn` path (argv[0] dispatch) is unaffected, because it executes the library
file in `nativeLibraryDir` directly.

### Manual check on the phone

1. Install `releases/ahura-mini-runtime-1.0.0-debug.apk`, open the app.
2. Status shows `Runtime: ready`, BusyBox 174,048 bytes, 33 applets, workspace path.
3. Type `ls -la && pwd` and press **Run**; type `sleep 20` and press **Cancel** (or Run
   then Run as background task).
4. Press **Self-test**; expect `Self-test: 16/16 passed`.
5. Type `rm -rf *` and press **Run**; a confirmation dialog must appear; press Cancel and
   check the folder is still there.

## Things that cannot be tested here

- APK install and launch on Android 11 (no device).
- `execve` from `nativeLibraryDir` and via `.bin` symlinks under Android SELinux.
- Foreground service notification and Android 14+ `dataSync` time limit.
- WorkManager scheduling on a phone without Google Play services.
- RAM and timing numbers (see `docs/MEASUREMENTS.md`).
