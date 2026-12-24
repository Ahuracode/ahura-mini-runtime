# Architecture

```
┌─────────────────────────────────────────────────────────────────────────┐
│ App surfaces (no terminal dependency in the runtime below this line)    │
│  MainActivity        RuntimeTaskService (foreground)  RuntimeJobWorker  │
│  command box,        dataSync notification            (WorkManager)     │
│  confirmation dialog                                                    │
└───────────────┬───────────────┬───────────────────────┬─────────────────┘
                │               │                       │
                ▼               ▼                       ▼
        RuntimeManager  (single owner: workspace, executors, logger, policy, modules)
                │
   uiExecutor / agentExecutor / serviceExecutor   ← GuardedRuntimeExecutor
   │   limits (timeout, script size, output cap, concurrency)
   │   CommandPolicy + confirmation handler (null for service → refuse)
   │   CommandLogger → workspace/.ahura/logs/commands.log (JSONL, 256 KB rotate)
   ▼
   BusyBoxExecutor (streaming, timeout, cancel, process groups, UTF-8-safe caps)
   │   EnvironmentManager: workspace, HOME, TMPDIR, PATH=<workspace>/.bin
   │   ProcessManager: registry, max 4 concurrent, cancel by pid
   ▼
   NativeProcess (JNI) ──► libahura_proc.so
   │   spawn(exec, argv, envp, cwd) → fork + setsid + execve, stdout/stderr pipes,
   │                                   /dev/null stdin, exec-error pipe
   │   waitFor(pid), killGroup(pid, sig)
   ▼
   libahura_busybox.so  (argv[0] dispatch: busybox / sh / applet)
   ▼
   /data/data/com.ahura.miniruntime/files/workspace   (HOME, cwd, .bin, .tmp, .ahura)
```

## Components

### Native

- **BusyBox 1.36.1** (`runtime/busybox/config.fragment`, `applets.txt`): `make allnoconfig`
  + the fragment as overrides, `oldconfig`, then built with the NDK for arm64-v8a, PIE,
  stripped, `-Wl,-z,max-page-size=16384`. Applets: `sh ash ls cp mv rm mkdir rmdir cat
  grep sed awk find xargs tar gzip head tail sort uniq wc chmod date env printf pwd
  readlink ln touch du df ps sleep ` plus the `busybox` meta applet.
  `build-busybox.sh` verifies that every applet in `applets.txt` is enabled in `.config`
  and checks the ELF (Bionic, interpreter `/system/bin/linker64`, 16 KB segment alignment).
- **libahura_proc.so** (`native/src/ahura_proc.c`, `ahura_proc_args.c`): the only place
  where processes are created. `spawn` takes the executable path, argv and envp arrays,
  returns `[pid, outFd, errFd]`; the JVM wraps the fds in `FileInputStream`s. No
  `ProcessBuilder`/`Runtime.exec` is used. It is also compiled for the host (glibc + JDK
  headers) so the same C code is exercised by the JVM tests.
- **W^X**: both libraries are in `app/src/main/jniLibs/arm64-v8a/` and packaged as
  `lib/arm64-v8a/*.so`; `extractNativeLibs=true` + `useLegacyPackaging=true` makes Android
  extract them to the read-only `nativeLibraryDir` where `execve` is allowed on Android
  10+. No ELF is written to or run from the workspace.

### Executor (`executor/com/ahura/miniruntime/executor/`)

| File | Role |
|---|---|
| `RuntimeExecutor.kt` | Interface, `ExecutionResult`, `ExecutionListener`, `ExecutionHandle` |
| `BusyBoxExecutor.kt` | Raw executor: argv building, streaming reader threads, timeout (124), cancel (SIGTERM → grace 300 ms → SIGKILL, exit 130/signal), output cap with marker, UTF-8-safe truncation |
| `NativeProcess.kt` | JNI object (`spawn`, `waitFor`, `killGroup`), loads `libahura_proc.so` |
| `ProcessManager.kt` | Active process registry, concurrency limit, cancel by pid |
| `EnvironmentManager.kt` | Workspace and `.bin` applet links, clean environment, cwd validation (canonical path inside workspace) |
| `GuardedRuntimeExecutor.kt` | Limits, policy + confirmation, logging, for both blocking and streaming calls |
| `CommandPolicy.kt` | Text check for destructive commands and out-of-workspace paths |
| `CommandLogger.kt` | JSONL log, rotation |
| `RuntimeLimits.kt`, `RuntimeInfo.kt` | Defaults (also in `runtime/config/runtime-defaults.json`), ELF/build info helpers |
| `RuntimeSelfTest.kt` | 16 checks run by the UI button and the instrumented test |

How a shell command runs: `executeShell(script, cwd, timeout)` → resolve/validate cwd →
`NativeProcess.spawn("<nativeLibraryDir>/libahura_busybox.so", ["sh", "-c", script], env, cwd)`
→ two reader threads append to capped buffers and call the listener → wait thread
enforces timeout/cancel → `ExecutionResult`. Environment for a command: `PATH=<workspace>/.bin`,
`HOME=<workspace>`, `TMPDIR=<workspace>/.tmp`, `PWD`, `AHURA_WORKSPACE`, `SHELL=sh`,
`LANG=C.UTF-8`, `TERM=dumb`, plus caller extras (extras win). `execute(listOf("ls","-la"))`
spawns `["busybox","ls","-la"]`; `execute(listOf("--list"))` spawns `["busybox","--list"]`.

### Agent layer (`agent/com/ahura/miniruntime/agent/`)

- `Workspace.kt`: resolve/read/write/edit/list confined to the workspace. Canonical path
  check + symlink escape check; `..` and absolute paths rejected with `SecurityException`.
- `AgentRuntime.kt`: tools `bash`, `read`, `write`, `edit`, `ls`, `grep`, `find` with Pi
  conventions (see PI_COMPATIBILITY.md), plus a system prompt describing the runtime.
- `AgentBackend.kt`: `AgentEvent`, `AgentHost`, `AgentBackend`, `UnavailableAgentBackend`,
  `PiCompatibility`.

### App

- `RuntimeManager`: creates the workspace, `.bin` links, executors, agent, modules;
  `initError` explains why the runtime is not ready (missing lib, JNI load failure).
- `MainActivity`: programmatic UI — status, command field, Run, Cancel, Self-test, Clear,
  "Run as background task", confirmation dialog for guarded commands.
- `RuntimeTaskService`: foreground service (`dataSync`, channel `runtime_tasks`, id 4201)
  for a running command, cancelled when the user stops it; not a promise of perpetual
  execution.
- `RuntimeJobWorker`: WorkManager one-time job; result in `workspace/.ahura/jobs/work-<id>.txt`;
  uses `serviceExecutor`, so destructive commands are refused.

## Workspace boundary and safety model

Two different layers, easy to confuse:

1. **Workspace boundary for structured file tools and cwd** — enforced in code
   (`Workspace.resolve`, `EnvironmentManager.resolveWorkingDirectory`). File tools cannot
   leave the workspace, and a command's working directory must be inside it.
2. **Command policy for shell text** — advisory. It flags `rm -rf`, wildcards, `chmod -R`,
   `find -delete/-exec`, `xargs rm`, `kill`/`mount`/`dd`, paths outside the workspace, `..`,
   `~`, `.bin` access and function definitions. Flagged commands need a user "yes" on the
   UI/agent path and are refused on the background path. It is a text check: a shell
   command can obfuscate paths. The shell runs as the app UID and can read what the app
   can read. See LIMITATIONS.md.

## Background execution

- Foreground service: shows an ongoing notification while a command runs from the UI; on
  Android 14+ the `dataSync` type requires the notification and has a time limit.
- WorkManager: deferrable jobs, survives restarts, OS decides timing; the app does not
  ask for battery-optimisation exemption.
