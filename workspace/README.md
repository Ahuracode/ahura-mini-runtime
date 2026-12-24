# workspace/

This host folder holds the workspace **tests** that are pushed to the phone and to the
device workspace. The workspace itself is created at runtime inside the app:
`/data/data/com.ahura.miniruntime/files/workspace/` (see `runtime/shell/AGENTS.md` for
what lives there on the device).

- `tests/run-all.sh` runs the three shell suites against one BusyBox binary
  (`AHURA_BUSYBOX=/path/to/busybox bash workspace/tests/run-all.sh`).
- `tests/test_shell.sh` - BusyBox ash and applet checks (60)
- `tests/test_filesystem.sh` - file and folder operations (54)
- `tests/test_executor.sh` - stdin/EOF, exit codes, streams, cwd, signals (26)

On the host they run against `runtime/out/host/busybox`; on the phone
`scripts/device-test.sh` copies them into the app's files dir and runs them with the
device's extracted `libahura_busybox.so` via `run-as`.
