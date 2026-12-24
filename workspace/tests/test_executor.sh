#!/bin/sh
# Shell-level checks of the executor contract: working directory, environment, exit codes,
# separate stdout/stderr, sequential and concurrent commands, and process cancellation.
# The JVM unit tests (scripts/test-host.sh) additionally cover timeouts, output limits and
# process-group kills through the real JNI executor.
set -u

BB="${AHURA_BUSYBOX:?set AHURA_BUSYBOX to the BusyBox binary}"
case "$BB" in /*) ;; *) BB="$(pwd)/$BB" ;; esac
WS="${AHURA_WORKSPACE:-$(mktemp -d)}"
mkdir -p "$WS/.bin" "$WS/.tmp" "$WS/work"
for a in busybox sh ash ls cp mv rm mkdir rmdir cat grep sed awk find xargs tar gzip head tail sort uniq wc chmod date env printf pwd readlink ln touch du df ps sleep; do
  ln -sf "$BB" "$WS/.bin/$a"
done

pass=0; fail=0
ok() { pass=$((pass + 1)); }
bad() { fail=$((fail + 1)); echo "FAIL: $1" >&2; }
check_eq() { if [ "$2" = "$3" ]; then ok; else bad "$1 (expected [$3], got [$2])"; fi; }

# Emulates one executor.executeShell(script, cwd, env) call.
# stdout -> $EXEC_OUT (default $WS/.out), stderr -> $EXEC_ERR (default $WS/.err), exit code on stdout.
exec_shell() {
  script="$1"; cwd="${2:-$WS/work}"; out="${EXEC_OUT:-$WS/.out}"; err="${EXEC_ERR:-$WS/.err}"
  ( cd "$cwd" && PATH="$WS/.bin" HOME="$WS" TMPDIR="$WS/.tmp" AHURA=1 AHURA_WORKSPACE="$WS" "$WS/.bin/sh" -c "$script" ) >"$out" 2>"$err"
  code=$?
  echo "$code"
}

# --- stdout, stderr, exit code ---
code="$(exec_shell 'echo to-stdout; echo to-stderr >&2')"
check_eq "exit 0 on success" "$code" "0"
check_eq "stdout captured" "$(cat "$WS/.out")" "to-stdout"
check_eq "stderr captured separately" "$(cat "$WS/.err")" "to-stderr"

code="$(exec_shell 'echo partial; exit 42')"
check_eq "non-zero exit code is reported" "$code" "42"
check_eq "output before failure is kept" "$(cat "$WS/.out")" "partial"

code="$(exec_shell 'nosuchapplet_ahura')"
check_eq "unknown command exit 127" "$code" "127"
case "$(cat "$WS/.err")" in *"not found"*) ok ;; *) bad "unknown command message" ;; esac

# --- working directory ---
exec_shell 'pwd' "$WS/work" >/dev/null
check_eq "working directory is the workspace" "$(cat "$WS/.out")" "$WS/work"
exec_shell 'mkdir sub && cd sub && pwd' >/dev/null
check_eq "cd inside the script" "$(cat "$WS/.out")" "$WS/work/sub"
exec_shell 'pwd' >/dev/null
check_eq "each command starts in the given directory" "$(cat "$WS/.out")" "$WS/work"
exec_shell 'pwd' "$WS/work/sub" >/dev/null
check_eq "explicit working directory" "$(cat "$WS/.out")" "$WS/work/sub"

# --- environment ---
exec_shell 'echo "$AHURA_WORKSPACE"; echo "${CUSTOM_VAR:-unset}"' >/dev/null
check_eq "runtime environment is set" "$(head -1 "$WS/.out")" "$WS"
check_eq "unknown variables are unset" "$(sed -n 2p "$WS/.out")" "unset"
( cd "$WS/work" && PATH="$WS/.bin" HOME="$WS" CUSTOM_VAR=hello "$WS/.bin/sh" -c 'echo "$CUSTOM_VAR"' ) >"$WS/.out"
check_eq "extra environment variables reach the command" "$(cat "$WS/.out")" "hello"
exec_shell 'echo "${ANDROID_DATA:-clean}"' >/dev/null
check_eq "app environment does not leak" "$(cat "$WS/.out")" "clean"

# --- sequential commands share the workspace ---
exec_shell 'echo first > shared.txt' >/dev/null
exec_shell 'echo second >> shared.txt' >/dev/null
exec_shell 'cat shared.txt' >/dev/null
check_eq "state persists across sequential commands" "$(tr '\n' '|' < "$WS/.out")" "first|second|"

# --- stdin is not interactive ---
exec_shell 'cat' >/dev/null
check_eq "commands that read stdin get EOF at once" "$(cat "$WS/.out")" ""
exec_shell 'read line; echo "read-exit:$?"' >/dev/null
case "$(cat "$WS/.out")" in read-exit:*) ok ;; *) bad "read on closed stdin" ;; esac

# --- concurrent commands ---
start=$(date +%s)
EXEC_OUT="$WS/o1" EXEC_ERR="$WS/e1" exec_shell 'sleep 1; echo one' >"$WS/c1" &
p1=$!
EXEC_OUT="$WS/o2" EXEC_ERR="$WS/e2" exec_shell 'sleep 1; echo two' >"$WS/c2" &
p2=$!
wait $p1; c1="$(cat "$WS/c1")"
wait $p2; c2="$(cat "$WS/c2")"
end=$(date +%s)
check_eq "concurrent command 1 exit" "$c1" "0"
check_eq "concurrent command 2 exit" "$c2" "0"
check_eq "concurrent command 1 output" "$(cat "$WS/o1")" "one"
check_eq "concurrent command 2 output" "$(cat "$WS/o2")" "two"
elapsed=$((end - start))
[ "$elapsed" -le 2 ] && ok || bad "two 1s commands should overlap (took ${elapsed}s)"

# --- cancel: kill the shell's child and wait for it ---
exec_shell 'sleep 30 & echo $! > bg.pid; wait $!; echo "wait-exit:$?"' >/dev/null 2>&1 &
runner=$!
i=0
while [ ! -s "$WS/work/bg.pid" ] && [ "$i" -lt 50 ]; do sleep 0.1 2>/dev/null || sleep 1; i=$((i + 1)); done
bgpid="$(cat "$WS/work/bg.pid" 2>/dev/null || echo 0)"
[ "$bgpid" -gt 0 ] && ok || bad "background pid was not written"
kill -TERM "$bgpid" 2>/dev/null
wait $runner
case "$(cat "$WS/.out")" in wait-exit:14[0-9]*) ok ;; *) bad "killed child should not exit 0 (got [$(cat "$WS/.out")])" ;; esac

# --- large output and binary safety (no NUL truncation in shell) ---
exec_shell 'i=0; while [ $i -lt 5000 ]; do echo "line $i"; i=$((i + 1)); done | wc -l' >/dev/null
check_eq "5000-line pipeline" "$(tr -d ' ' < "$WS/.out")" "5000"

cd /
[ -n "${AHURA_KEEP_WORKSPACE:-}" ] || rm -rf "$WS"
echo "test_executor.sh: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
