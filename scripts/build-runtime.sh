#!/usr/bin/env bash
# Build everything the APK needs from native sources and stage runtime assets.
#
#   scripts/build-runtime.sh                 # BusyBox (if missing or FORCE_BUSYBOX=1) + JNI helper + assets
#   scripts/build-runtime.sh --skip-busybox  # reuse app/src/main/jniLibs/arm64-v8a/libahura_busybox.so
#
# Outputs:
#   app/src/main/jniLibs/arm64-v8a/libahura_busybox.so   minimal BusyBox (argv[0] dispatch, symlinks in workspace/.bin)
#   app/src/main/jniLibs/arm64-v8a/libahura_proc.so      JNI spawn/wait/kill helper
#   app/src/main/assets/runtime/...                      applet list, defaults, module manifests, AGENTS.md
#   runtime/out/arm64-v8a/                               build reports and sizes
#
# Environment: ANDROID_NDK_HOME, ANDROID_API (default 26), ANDROID_HOME (for the fallback NDK search).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
API="${ANDROID_API:-26}"
JNI_OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
ASSETS="$ROOT/app/src/main/assets/runtime"
OUT="$ROOT/runtime/out"
SKIP_BUSYBOX=0
[ "${1:-}" = "--skip-busybox" ] && SKIP_BUSYBOX=1
die() { echo "error: $*" >&2; exit 1; }

# ---------- NDK ----------
NDK="${ANDROID_NDK_HOME:-}"
if [ -z "$NDK" ]; then
  for c in "${ANDROID_HOME:-/nonexistent}"/ndk/* "$HOME"/Android/Sdk/ndk/* /tmp/tc/ndk/android-ndk-*; do
    [ -d "$c/toolchains/llvm/prebuilt" ] && NDK="$c"
  done
fi
[ -n "$NDK" ] && [ -d "$NDK" ] || die "NDK not found. Set ANDROID_NDK_HOME."
HOST_TAG="linux-x86_64"
[ -d "$NDK/toolchains/llvm/prebuilt/$HOST_TAG" ] || HOST_TAG="$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)"
TOOLBIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
CC="$TOOLBIN/aarch64-linux-android${API}-clang"
READELF="$TOOLBIN/llvm-readelf"

# ---------- 1. BusyBox ----------
if [ "$SKIP_BUSYBOX" = "1" ] && [ -f "$JNI_OUT/libahura_busybox.so" ]; then
  echo "BusyBox: reusing $JNI_OUT/libahura_busybox.so"
else
  "$ROOT/scripts/build-busybox.sh"
fi
[ -f "$JNI_OUT/libahura_busybox.so" ] || die "libahura_busybox.so missing"

# ---------- 2. JNI process helper ----------
mkdir -p "$JNI_OUT" "$OUT/arm64-v8a"
"$CC" -shared -fPIC -O2 -Wall -Wextra -Werror=implicit-function-declaration \
  -Wl,--gc-sections -Wl,-z,max-page-size=16384 -Wl,--build-id=sha1 \
  "$ROOT/native/src/ahura_proc.c" -o "$JNI_OUT/libahura_proc.so"
$READELF -l "$JNI_OUT/libahura_proc.so" > "$OUT/arm64-v8a/jni-elf-program-headers.txt"
$READELF -d "$JNI_OUT/libahura_proc.so" > "$OUT/arm64-v8a/jni-elf-dynamic.txt"
grep -q "0x4000" "$OUT/arm64-v8a/jni-elf-program-headers.txt" || die "libahura_proc.so is not 16 KB aligned"
grep -q "libc.so" "$OUT/arm64-v8a/jni-elf-dynamic.txt" || die "libahura_proc.so is not linked against Bionic libc"
echo "JNI helper: $JNI_OUT/libahura_proc.so ($(stat -c %s "$JNI_OUT/libahura_proc.so") bytes)"

# ---------- 3. Stage runtime assets ----------
rm -rf "$ASSETS"
mkdir -p "$ASSETS/modules"
cp "$ROOT/runtime/config/applets.txt" "$ASSETS/applets.txt"
cp "$ROOT/runtime/config/runtime-defaults.json" "$ASSETS/runtime-defaults.json"
cp "$ROOT/runtime/shell/AGENTS.md" "$ASSETS/AGENTS.md"
for module_dir in "$ROOT"/runtime/modules/*/; do
  [ -f "$module_dir/module.json" ] || continue
  id="$(basename "$module_dir")"
  mkdir -p "$ASSETS/modules/$id"
  cp "$module_dir/module.json" "$ASSETS/modules/$id/module.json"
done
echo "Assets staged: $(ls "$ASSETS" | tr '\n' ' ')"

# ---------- 4. Report ----------
BB_SIZE=$(stat -c %s "$JNI_OUT/libahura_busybox.so")
PROC_SIZE=$(stat -c %s "$JNI_OUT/libahura_proc.so")
cat > "$OUT/arm64-v8a/runtime-report.json" <<REPORT
{
  "abi": "arm64-v8a",
  "minApi": $API,
  "busybox": { "file": "libahura_busybox.so", "bytes": $BB_SIZE, "sha256": "$(sha256sum "$JNI_OUT/libahura_busybox.so" | cut -d' ' -f1)" },
  "jniHelper": { "file": "libahura_proc.so", "bytes": $PROC_SIZE, "sha256": "$(sha256sum "$JNI_OUT/libahura_proc.so" | cut -d' ' -f1)" },
  "totalNativeBytes": $((BB_SIZE + PROC_SIZE))
}
REPORT
cat "$OUT/arm64-v8a/runtime-report.json"
