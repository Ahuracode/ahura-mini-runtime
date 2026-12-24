#!/bin/sh
# Filesystem and text-processing tests for the BusyBox applets in Ahura Mini Runtime.
# Inside run() only the runtime's applets are on PATH; the harness uses tr/cut/awk only
# outside run() to format values for comparison.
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

run() {
  ( cd "$WS" && PATH="$WS/.bin" HOME="$WS" TMPDIR="$WS/.tmp" "$WS/.bin/sh" -c "$1" )
}

# --- project layout in the workspace ---
run 'mkdir -p project/src project/docs project/empty && echo "int main(){}" > project/src/main.c && echo "# Docs" > project/docs/readme.md && echo "notes" > project/notes.txt'
check_eq "nested mkdir" "$(run '[ -d project/src ] && [ -d project/docs ] && echo ok')" "ok"
check_eq "create/read file" "$(run 'cat project/docs/readme.md')" "# Docs"
check_eq "ls -la works on directory" "$(run 'ls -la project | grep -c "src"')" "1"
check_eq "ls -R listing" "$(run 'ls -R project | grep -c "main.c"')" "1"

# --- copy, move, rename, remove ---
check_eq "cp file" "$(run 'cp project/notes.txt project/notes.bak && cat project/notes.bak')" "notes"
check_eq "cp -r directory" "$(run 'cp -r project/docs project/docs-copy && cat project/docs-copy/readme.md')" "# Docs"
check_eq "mv rename" "$(run 'mv project/notes.bak project/notes2.txt && ls project/notes2.txt')" "project/notes2.txt"
check_eq "rm file" "$(run 'rm project/notes2.txt && [ ! -f project/notes2.txt ] && echo gone')" "gone"
check_eq "rm -r directory" "$(run 'rm -r project/docs-copy && [ ! -d project/docs-copy ] && echo gone')" "gone"
check_eq "rmdir empty directory" "$(run 'rmdir project/empty && [ ! -d project/empty ] && echo gone')" "gone"
check_eq "rm -f missing is quiet" "$(run 'rm -f does-not-exist && echo ok')" "ok"
check_eq "rm missing fails" "$(run 'rm does-not-exist 2>/dev/null; echo $?')" "1"

# --- symlinks and permissions ---
check_eq "ln -s + readlink" "$(run 'ln -s src project/srclink && readlink project/srclink')" "src"
check_eq "read through symlink" "$(run 'cat project/srclink/main.c')" "int main(){}"
check_eq "ln hard link shares inode" "$(run 'ln project/notes.txt project/notes-hard.txt && a=$(ls -i project/notes.txt | awk "{print \$1}") && b=$(ls -i project/notes-hard.txt | awk "{print \$1}") && [ "$a" = "$b" ] && echo ok')" "ok"
check_eq "chmod modes" "$(run 'touch p.txt && chmod 640 p.txt && ls -l p.txt' | cut -c1-10)" "-rw-r-----"

# --- find ---
check_eq "find type f" "$(run 'find project -type f | sort' | tr '\n' ',')" "project/docs/readme.md,project/notes-hard.txt,project/notes.txt,project/src/main.c,"
check_eq "find type d" "$(run 'find project -type d | sort' | tr '\n' ',')" "project,project/docs,project/src,"
check_eq "find name" "$(run 'find project -type f -name "*.md"')" "project/docs/readme.md"
check_eq "find maxdepth" "$(run 'find project -maxdepth 1 -type f | sort' | tr '\n' ',')" "project/notes-hard.txt,project/notes.txt,"
check_eq "find negated name" "$(run 'find project -type f ! -name "*.txt" | sort' | tr '\n' ',')" "project/docs/readme.md,project/src/main.c,"
check_eq "find + xargs" "$(run 'find project/docs -type f | xargs cat')" "# Docs"

# --- text processing ---
echo "banana" > "$WS/list.txt"
echo "apple" >> "$WS/list.txt"
echo "cherry" >> "$WS/list.txt"
echo "apple" >> "$WS/list.txt"
check_eq "sort" "$(run 'sort list.txt' | tr '\n' ',')" "apple,apple,banana,cherry,"
check_eq "sort -r" "$(run 'sort -r list.txt | head -1')" "cherry"
check_eq "uniq -c" "$(run 'sort list.txt | uniq -c' | awk '{print $2":"$1}' | tr '\n' ',')" "apple:2,banana:1,cherry:1,"
check_eq "sort -n" "$(run 'printf "10\n2\n1\n" | sort -n' | tr '\n' ',')" "1,2,10,"
check_eq "grep -v" "$(run 'grep -v "apple" list.txt' | tr '\n' ',')" "banana,cherry,"
check_eq "grep -c" "$(run 'grep -c "apple" list.txt')" "2"
check_eq "grep -i" "$(run 'echo "APPLE" | grep -ci apple')" "1"
check_eq "grep basic regex" "$(run 'echo "abc123" | grep -c "^[a-c]*[0-9]*$"')" "1"
check_eq "grep -r" "$(run 'grep -rn "main" project/src')" "project/src/main.c:1:int main(){}"
check_eq "grep -C context" "$(run 'printf "a\nb\nc\nd\n" | grep -C 1 "b"' | tr '\n' ',')" "a,b,c,"
check_eq "sed substitution" "$(run 'echo "a-b-c" | sed "s/-/+/g"')" "a+b+c"
check_eq "sed delete line" "$(run 'printf "1\n2\n3\n" | sed "2d"' | tr '\n' ',')" "1,3,"
check_eq "sed address range" "$(run 'printf "a\nb\nc\nd\n" | sed -n "2,3p"' | tr '\n' ',')" "b,c,"
check_eq "awk fields" "$(run 'printf "x 10\ny 20\n" | awk "{print \$1, \$2 * 2}"' | tr '\n' ',')" "x 20,y 40,"
check_eq "awk BEGIN/END" "$(run 'printf "1\n2\n3\n" | awk "BEGIN {s=0} {s+=\$1} END {print s}"')" "6"
check_eq "awk regex" "$(run 'printf "foo\nbar\n" | awk "/^b/ {print}"')" "bar"
check_eq "head -c" "$(run 'printf "abcdef" | head -c 3')" "abc"
check_eq "tail -n" "$(run 'printf "1\n2\n3\n" | tail -n 1')" "3"
check_eq "wc -l" "$(run 'printf "a b\nc d\n" | wc -l' | tr -d ' ')" "2"
check_eq "xargs with -n" "$(run 'printf "a b c\n" | xargs -n 1 printf "item %s\n"' | tr '\n' ',')" "item a,item b,item c,"

# --- archives ---
run 'mkdir -p pack/inner && printf "one\n" > pack/one.txt && printf "two\n" > pack/inner/two.txt'
check_eq "tar czf creates archive" "$(run 'tar czf pack.tgz pack && [ -s pack.tgz ] && echo ok')" "ok"
check_eq "tar tzf lists entries" "$(run 'tar tzf pack.tgz' | grep -c "pack/inner/two.txt")" "1"
check_eq "tar xzf extracts" "$(run 'mkdir unpack && tar xzf pack.tgz -C unpack && cat unpack/pack/inner/two.txt')" "two"
check_eq "tar cf plain" "$(run 'tar cf plain.tar pack && mkdir unpack2 && tar xf plain.tar -C unpack2 && cat unpack2/pack/one.txt')" "one"
check_eq "gzip file" "$(run 'cp pack/one.txt one.txt && gzip one.txt && [ -f one.txt.gz ] && gzip -d one.txt.gz && cat one.txt')" "one"
check_eq "gzip -c -d pipe" "$(run 'printf "piped\n" | gzip -c | gzip -dc')" "piped"

# --- disk and process info ---
check_eq "du -s" "$(run 'du -s project | awk "{print (\$1 > 0) ? \"ok\" : \"bad\"}"')" "ok"
check_contains "df header" "$(run 'df')" "Filesystem"
check_eq "ps lists something" "$(run 'ps | head -1 | wc -l' | tr -d ' ')" "1"

# --- errors ---
check_eq "cat missing file fails" "$(run 'cat missing.txt 2>/dev/null; echo $?')" "1"
check_eq "mkdir existing dir fails" "$(run 'mkdir project 2>/dev/null; echo $?')" "1"
check_eq "unknown applet fails" "$(run 'nosuchapplet 2>/dev/null; echo $?')" "127"

cd /
[ -n "${AHURA_KEEP_WORKSPACE:-}" ] || rm -rf "$WS"
echo "test_filesystem.sh: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
