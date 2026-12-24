#!/usr/bin/env bash
# Runs the three shell test suites against one BusyBox binary.
#   AHURA_BUSYBOX=/path/to/busybox workspace/tests/run-all.sh
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
[ -n "${AHURA_BUSYBOX:-}" ] || { echo "error: set AHURA_BUSYBOX" >&2; exit 2; }
[ -x "$AHURA_BUSYBOX" ] || { echo "error: AHURA_BUSYBOX is not executable: $AHURA_BUSYBOX" >&2; exit 2; }

status=0
for test in test_shell.sh test_filesystem.sh test_executor.sh; do
  echo "== $test"
  AHURA_BUSYBOX="$AHURA_BUSYBOX" bash "$HERE/$test" || status=1
done
exit "$status"
