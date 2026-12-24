# Ahura Mini Runtime workspace

This folder is the agent workspace. It is also HOME and the default working directory
for every command. All structured file tools (read, write, edit, ls, grep, find) stay
inside this folder.

## What this runtime is

- BusyBox ash and a small set of BusyBox applets, running directly on the Android kernel
  as the app's own user. No root, no PRoot, no virtual machine, no full Linux distribution.
- No Node.js, no Python, no Git, no compiler and no network tools in the core.

Applets: `sh ash ls cp mv rm mkdir rmdir cat grep sed awk find xargs tar gzip head tail
sort uniq wc chmod date env printf pwd readlink ln touch du df ps sleep`

## How to use it

- Run shell code with the `bash` tool, or on the device with the command box.
- Files created by `write`/`edit` are UTF-8 text.
- Scripts with a `#!/bin/sh` first line do not start directly (there is no `/bin/sh`).
  Run them as `sh script.sh`.
- Use relative paths. Absolute paths outside this folder need the user's confirmation.
- Command output is truncated to the last 2000 lines or 50 KB. The full output is saved
  in `.ahura/tool-output/` when that happens. Use `read` or `grep` for more context.
- Commands have a timeout (default 30 s, maximum 10 min). Split long work into steps.

## Folders

- `.bin/`  applet links used by the shell (managed by the runtime, do not edit)
- `.tmp/`  TMPDIR
- `.ahura/logs/commands.log`  command log (JSON lines, rotated at 256 KB)
- `.ahura/tool-output/`  full output of truncated tool results

## Safety

- Destructive commands (`rm -rf`, deleting at the workspace root, `chmod -R`, ...) and
  commands that touch paths outside this folder ask the user for confirmation.
- The shell runs with the app's own permissions. It is not a security sandbox. Keep to
  the workspace and do not try to read other apps' data.
