# Limitations

Plain list of what this runtime does not do, and what was not verified.

## Not verified on a real device

The whole build and test here ran on a Linux x86_64 host with no Android device, no
emulator and no KVM. Therefore:

- **APK install and launch on Android 11** was not run. The APK was checked with `aapt2`,
  `apksigner`, `zipalign` and `unzip`, not executed.
- **Executing `libahura_busybox.so` from `nativeLibraryDir`** and executing `.bin/<applet>`
  symlinks through SELinux was not observed on Android. The native `spawn` path executes
  the library file directly (argv[0] dispatch, no symlink needed); the symlinks are for
  shell-level applet calls inside scripts. If a device blocks symlink execution from
  `filesDir` (it should not — the target is in the read-only native library directory,
  which is allowed on Android 10+), shell scripts calling `ls`, `grep`, ... via PATH would
  fail while the Kotlin API would still work. `scripts/device-test.sh` checks exactly this.
- **Foreground service** notification behaviour, Android 14/15 `dataSync` time limit and
  notification permission prompt: not observed.
- **WorkManager** scheduling: not observed.
- **Idle RAM, RAM while running a command, shell startup time, installed size** on the
  phone: not measured. `scripts/measure-device.sh` measures them.

## Runtime limits by design

- **Not a security sandbox.** The shell runs as the app's UID (`u0_aXXX`). It can read
  world-readable files (for example `/system/build.prop`, `/proc/cpuinfo`), and it can
  read the app's own data. `CommandPolicy` is a text check that asks the user about risky
  commands on the UI/agent path and refuses them on the background path; it does not stop
  an obfuscated command. The workspace boundary is enforced in code for the structured
  file tools (`read`/`write`/`edit`/`ls`/`grep`/`find`) and for the working directory, not
  for every shell path.
- **No root, no PRoot, no QEMU/Docker, no full Linux.** No package manager, no `/etc`, no
  system users, no `apt`.
- **No Node.js, no Python, no Git, no curl, no compiler, no SQLite** in the core (the
  module manifests are design-only).
- **Pi agent not embedded.** Pi is TypeScript on Node/Bun; there is no JS runtime here.
  `AgentBackend` is the seam; `UnavailableAgentBackend` is what is wired today.
- **No `INTERNET` permission** in the core. Any network feature needs a separate build.

## Shell and applet limits (BusyBox 1.36.1, minimal config)

- 33 applet names: `sh ash busybox ls cp mv rm mkdir rmdir cat grep sed awk find xargs tar
  gzip head tail sort uniq wc chmod date env printf pwd readlink ln touch du df ps sleep `.
- No `tr`, `cut`, `tee`, `od`, `split`, `diff`, `patch`, `wget`, `vi`, `less`, `which`,
  `stat`, `mktemp`, `base64`, `bc`, `timeout`, `kill` applet (shell `kill` builtin exists
  in ash).
- No `/bin/sh`, no `/usr/bin/env`: a script with `#!/bin/sh` cannot be started directly
  (`./script.sh`); run it as `sh script.sh`.
- `sleep 0.1` (fractional) is rejected — `CONFIG_FLOAT_DURATION` is off; use whole seconds.
- `find -not` is not supported; use `! -name ...`. `find -delete` and `-exec` are not
  available.
- `readlink -f` is not supported (only plain `readlink`).
- `xargs -0` is not supported.
- `ls -l` prints no `total` line (BusyBox default).
- `ps` prints no header and lists all processes visible to the app UID.
- `awk` is BusyBox awk (no gawk extensions), `sed` is BusyBox sed (no `-i` in-place
  editing; use a temp file and `mv`).
- `tar` handles tar and `.tar.gz`; no xz/bzip2.
- Jobs: `&`, `wait`, job control inside one script work; background jobs are killed when
  the command is cancelled or times out (process group kill). They do not survive the
  command finishing if they keep stdout/stderr open — the executor waits for EOF on the
  pipes, so a script that starts a daemon holding stdout will run until the timeout; use
  `>file 2>&1 </dev/null &` to detach.
- Environment: `PATH` contains only `.bin` applets, `HOME` = workspace, `TMPDIR` =
  `.tmp`; the app does not expose Android system environment variables.

## Executor limits

- Defaults: timeout 30 s (max 600 s; raw `BusyBoxExecutor` treats `timeout <= 0` as
  unlimited, the guarded executor maps 0 to 30 s), script 32 KiB, output 256 KiB per
  stream (extra output is dropped and the marker `[ahura: output truncated]` is appended),
  max 4 concurrent commands, 300 ms between SIGTERM and SIGKILL.
- Output is decoded as UTF-8; invalid bytes become replacement characters. Binary output
  is not supported.
- No stdin: every command gets `/dev/null` as stdin. Interactive programs do not work.
- No pseudo-terminal: programs that check `isatty` see a pipe; colour and line editing are
  off. `TERM=dumb`.
- Cancellation kills the process group of the command (`setsid`), so children that did not
  start their own session are killed too.
- Timeout exit code 124, cancel exit code 130 if the process exited 0, otherwise the
  signal code (143/137); refusal/spawn failure 126; unknown applet 127.
- The command log is a plain JSONL file in the workspace (rotated at 256 KB, one old file
  kept); it records commands in clear text and is readable by anything in the workspace.

## Agent layer limits

- Tools follow Pi's names and output conventions but are not Pi: no extensions, no skills,
  no MCP, no image/PDF reading, no fuzzy edit, no `grep -C` context.
- `grep`/`find`/`ls` skip `.bin`, `.tmp`, `.ahura` and `.git`.
- `bash` tool timeout is in seconds (Pi convention), capped by the executor maximum.
- Truncated `bash` output keeps the **tail** (the end matters most for build errors), as
  Pi does; the full output file is the complete stream.

## Android platform limits

- Foreground service: on Android 14+ `dataSync` foreground services have a daily time
  limit and need `FOREGROUND_SERVICE_DATA_SYNC` (declared); Android 13+ needs the
  notification permission for the notification to be visible (declared). The app does not
  ask to be exempt from battery optimisation. Long background work can be stopped by the
  OS at any time — no promise of perpetual execution.
- WorkManager jobs are deferrable: the OS chooses when to run them; Doze can delay them.
- Doze/App Standby can suspend a backgrounded app and its children.
- Android 10+ blocks `execve` on files in writable app-home directories. This runtime
  never does that; everything executable comes from `nativeLibraryDir`.
- 16 KB page devices (Android 15+): the native libs are built with
  `-Wl,-z,max-page-size=16384`.
- Android 12+ "phantom process killer" limits the number of child processes per app
  (32 on phones by default); the executor's concurrency limit (4) stays far below it.
- Only `arm64-v8a`. No 32-bit or x86 ABI.
- APKs in `releases/` are signed with the Android debug key: installable with "install
  unknown apps", not publishable.

## Build limits

- `scripts/build-busybox.sh` downloads BusyBox 1.36.1 from busybox.net unless
  `BUSYBOX_TARBALL` points to a local tarball.
- First build takes about 5 minutes on 2 cores (BusyBox `make`); rebuilds with
  `AHURA_REUSE=1` reuse the cached tree.
- Release APK signing uses the debug key by design; replace `signingConfig` in
  `app/build.gradle.kts` for a real release key.
