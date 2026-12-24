#!/bin/sh
# Shell (BusyBox ash) tests for Ahura Mini Runtime.
# Run on the host:  AHURA_BUSYBOX=/path/to/busybox sh workspace/tests/test_shell.sh
# Run on a device:  AHURA_BUSYBOX=/data/app/.../lib/arm64/libahura_busybox.so AHURA_WORKSPACE=/data/data/.../files/workspace/test sh test_shell.sh
#
# Inside run() the environment is exactly what the runtime gives to commands: PATH contains
# only the applet symlinks in .bin (plus busybox), HOME is the workspace, TMPDIR is .tmp.
# Commands the runtime does not ship (tr, cut, ...) are only used by the harness itself.
set -u

BB="${AHURA_BUSYBOX:?set AHURA_BUSYBOX to the BusyBox binary}"
case "$BB" in /*) ;; *) BB="$(pwd)/$BB" ;; esac
WS="${AHURA_WORKSPACE:-$(mktemp -d)}"
mkdir -p "$WS/.bin" "$WS/.tmp"
for a in busybox sh ash ls cp mv rm mkdir rmdir cat grep sed awk find xargs tar gzip head tail sort uniq wc chmod date env printf pwd readlink ln touch du df ps sleep; do
  ln -sf "$BB" "$WS/.bin/$a"
done

pass=0; fail=0
ok() { pass=$((pass + 1)); }
bad() { fail=$((fail + 1)); echo "FAIL: $1" >&2; }
check_eq() { if [ "$2" = "$3" ]; then ok; else bad "$1 (expected [$3], got [$2])"; fi; }
check_contains() { case "$2" in *"$3"*) ok ;; *) bad "$1 (missing [$3] in [$2])" ;; esac; }

# Run a script with the workspace environment, like the executor does.
run() {
  ( cd "$WS" && PATH="$WS/.bin" HOME="$WS" TMPDIR="$WS/.tmp" "$WS/.bin/sh" -c "$1" )
}

# --- busybox meta applet ---
list="$(run 'busybox --list')"
check_contains "busybox --list has sh" "$list" "sh"
check_contains "busybox --list has ls" "$list" "ls"
check_contains "busybox --list has awk" "$list" "awk"
check_contains "busybox --list has xargs" "$list" "xargs"
check_contains "busybox --list has sleep" "$list" "sleep"
check_eq "busybox ls -la" "$(run 'busybox ls -la' | grep -c " \.bin$")" "1"
check_eq "busybox sh -c" "$(run 'busybox sh -c "echo Ahura"')" "Ahura"
check_eq "applet by name via .bin symlink" "$(run 'echo via-symlink')" "via-symlink"
check_eq ".bin entries are symlinks" "$(run '[ -L .bin/ls ] && echo symlink')" "symlink"

# --- basics ---
check_eq "echo Ahura" "$(run 'echo Ahura')" "Ahura"
check_eq "pwd is workspace" "$(run 'pwd')" "$WS"
check_eq "exit status" "$(run 'exit 7'; echo $?)" "7"
check_eq "command not found status" "$(run 'nosuchcommand_ahura 2>/dev/null'; echo $?)" "127"
check_eq "stderr is separate from stdout" "$(run 'echo out; echo err >&2' 2>/dev/null)" "out"
check_eq "stderr can be captured" "$(run 'echo err >&2' 2>&1 >/dev/null)" "err"

# --- variables, expansion, arithmetic ---
check_eq "variables" "$(run 'name=Ahura; echo "hello $name"')" "hello Ahura"
check_eq "default expansion" "$(run 'echo "${UNSET_VAR_XYZ:-fallback}"')" "fallback"
check_eq "arithmetic" "$(run 'n=0; while [ "$n" -lt 5 ]; do n=$((n + 1)); done; echo $n')" "5"
check_eq "arithmetic expression" "$(run 'echo $((6 * 7))')" "42"
check_eq "command substitution" "$(run 'echo "today: $(printf ok)"')" "today: ok"
check_eq "quotes keep spaces" "$(run 'x="a  b"; printf "[%s]" "$x"')" "[a  b]"
check_eq "for loop" "$(run 'for i in 1 2 3; do printf "%s-" "$i"; done')" "1-2-3-"
check_eq "case" "$(run 'x=beta; case "$x" in alpha) echo A;; beta) echo B;; *) echo C;; esac')" "B"
check_eq "function" "$(run 'double() { echo $(($1 * 2)); }; double 21')" "42"
check_eq "test builtin" "$(run 'if [ -d . ]; then echo dir; fi')" "dir"
check_eq "getopts" "$(run 'set -- -a -b value; while getopts ab: o; do echo "$o=${OPTARG:-}"; done' | tr '\n' '|')" "a=|b=value|"
check_eq "subshell does not leak" "$(run 'x=outer; (x=inner; echo $x); echo $x' | tr '\n' '|')" "inner|outer|"

# --- pipelines and redirection ---
check_eq "pipeline" "$(run 'printf "c\nb\na\n" | sort | head -2 | tail -1')" "b"
check_eq "redirect and append" "$(run 'echo one > f.txt; echo two >> f.txt; cat f.txt' | tr '\n' '|')" "one|two|"
check_eq "pipe status" "$(run 'nosuchcommand_ahura 2>/dev/null | cat; echo $?')" "0"
check_eq "here document" "$(run 'cat <<EOF
line1
line2
EOF' | tr '\n' '|')" "line1|line2|"
check_eq "stdin to applet" "$(run 'printf "b\na\n" | sort' | tr '\n' '|')" "a|b|"

# --- scripts ---
cat > "$WS/script.sh" <<'EOS'
#!/bin/sh
greet() { echo "hello $1"; }
for name in Ahura Runtime; do
  greet "$name"
done
EOS
check_eq "sh script.sh" "$(run 'sh script.sh' | tr '\n' '|')" "hello Ahura|hello Runtime|"

# --- applets through PATH ---
mkdir -p "$WS/tree/sub"
echo "alpha" > "$WS/tree/a.txt"
echo "beta" > "$WS/tree/sub/b.txt"
check_eq "cat" "$(run 'cat tree/a.txt')" "alpha"
check_eq "cp" "$(run 'cp tree/a.txt tree/c.txt && cat tree/c.txt')" "alpha"
check_eq "mv" "$(run 'mv tree/c.txt tree/d.txt && ls tree/d.txt')" "tree/d.txt"
check_eq "mkdir/rmdir" "$(run 'mkdir -p tree/x/y && rmdir tree/x/y && echo ok')" "ok"
check_eq "grep recursive" "$(run 'grep -rn "beta" tree')" "tree/sub/b.txt:1:beta"
check_eq "grep -F literal" "$(run 'grep -rF "alpha" tree' | sort | tr '\n' ',')" "tree/a.txt:alpha,tree/d.txt:alpha,"
check_eq "sed" "$(run 'echo "hello world" | sed "s/world/Ahura/"')" "hello Ahura"
check_eq "sed -i" "$(run 'echo "old" > s.txt; sed -i "s/old/new/" s.txt; cat s.txt')" "new"
check_eq "awk" "$(run 'printf "a 1\nb 2\n" | awk "{sum += \$2} END {print sum}"')" "3"
check_eq "find name" "$(run 'find tree -type f -name "*.txt" | sort' | tr '\n' ',')" "tree/a.txt,tree/d.txt,tree/sub/b.txt,"
check_eq "xargs" "$(run 'printf "tree/a.txt\ntree/d.txt\n" | xargs wc -l' | tail -1 | awk '{print $1, $2}')" "2 total"
check_eq "head/tail" "$(run 'printf "1\n2\n3\n4\n" | head -2 | tail -1')" "2"
check_eq "uniq" "$(run 'printf "a\na\nb\n" | uniq' | tr '\n' ',')" "a,b,"
check_eq "wc -w" "$(run 'printf "a b c\n" | wc -w' | tr -d ' ')" "3"
check_eq "wc -l" "$(run 'printf "1\n2\n3\n" | wc -l' | tr -d ' ')" "3"
check_eq "printf" "$(run 'printf "%s=%d\n" answer 42')" "answer=42"
check_eq "env" "$(run 'FOO=bar env | grep "^FOO="')" "FOO=bar"
check_eq "date" "$(run 'date +%Y | grep -c "^[0-9][0-9][0-9][0-9]$"')" "1"
check_eq "touch + test -f" "$(run 'touch t.txt && [ -f t.txt ] && echo yes')" "yes"
check_eq "chmod + test -x" "$(run 'echo "#!/bin/sh" > x.sh; chmod 755 x.sh; [ -x x.sh ] && echo yes')" "yes"
check_eq "ln -s + readlink" "$(run 'ln -s tree/a.txt link.txt && readlink link.txt')" "tree/a.txt"
check_eq "tar + gzip roundtrip" "$(run 'tar czf t.tgz tree && mkdir out && tar xzf t.tgz -C out && cat out/tree/sub/b.txt')" "beta"
check_eq "gzip -dc" "$(run 'printf "zipped\n" | gzip | gzip -dc')" "zipped"
check_eq "du" "$(run 'du -s tree | awk "{print (\$1 > 0) ? \"yes\" : \"no\"}"')" "yes"
check_contains "df shows a filesystem" "$(run 'df | head -2')" "Filesystem"
check_eq "ps lists processes" "$(run 'ps | head -1 | wc -l' | tr -d ' ')" "1"
check_eq "sleep" "$(run 'sleep 1; echo woke')" "woke"

cd /
[ -n "${AHURA_KEEP_WORKSPACE:-}" ] || rm -rf "$WS"
echo "test_shell.sh: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
