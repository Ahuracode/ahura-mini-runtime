#!/usr/bin/env bash
# Build the minimal BusyBox for Ahura Mini Runtime.
#
#   scripts/build-busybox.sh            # ARM64 Android binary -> jniLibs + runtime/out
#   scripts/build-busybox.sh --host     # x86_64 host binary -> runtime/out/host (host tests only)
#
# Environment:
#   ANDROID_NDK_HOME   NDK r27+ (r28c tested). Defaults to $ANDROID_HOME/ndk/*, ~/Android/Sdk/ndk/*, /tmp/tc/ndk/*.
#   ANDROID_API        Minimum API level (default 26 = Android 8.0).
#   BUSYBOX_VERSION    Default 1.36.1.
#   BUSYBOX_TARBALL    Optional pre-downloaded busybox-<version>.tar.bz2.
#   CACHE_DIR          Download/work cache (default runtime/.cache; not committed).
#   AHURA_REUSE=1      Skip configure/make when the cached source tree already has a built busybox.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VERSION="${BUSYBOX_VERSION:-1.36.1}"
API="${ANDROID_API:-26}"
CACHE="${CACHE_DIR:-$ROOT/runtime/.cache}"
OUT="$ROOT/runtime/out"
FRAGMENT="$ROOT/runtime/busybox/config.fragment"
APPLETS="$ROOT/runtime/busybox/applets.txt"
MODE="android"
[ "${1:-}" = "--host" ] && MODE="host"

die() { echo "error: $*" >&2; exit 1; }

# ---------- locate toolchain ----------
if [ "$MODE" = "android" ]; then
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
  STRIP="$TOOLBIN/llvm-strip"
  READELF="$TOOLBIN/llvm-readelf"
  [ -x "$CC" ] || die "NDK clang not found at $CC"
else
  CC="${HOST_CC:-gcc}"
  STRIP="${HOST_STRIP:-strip}"
  READELF="${HOST_READELF:-readelf}"
fi

# ---------- fetch and unpack BusyBox ----------
mkdir -p "$CACHE"
TARBALL="$CACHE/busybox-$VERSION.tar.bz2"
if [ ! -f "$TARBALL" ]; then
  if [ -n "${BUSYBOX_TARBALL:-}" ]; then cp "$BUSYBOX_TARBALL" "$TARBALL"; else
    curl -fsSL -o "$TARBALL" "https://busybox.net/downloads/busybox-$VERSION.tar.bz2" || die "BusyBox download failed"
  fi
fi
SRC="$CACHE/busybox-$VERSION-src"
if [ ! -d "$SRC" ]; then
  mkdir -p "$SRC"
  tar xjf "$TARBALL" -C "$SRC" --strip-components=1
fi

# ---------- configure + build ----------
cd "$SRC"
if [ "${AHURA_REUSE:-0}" = "1" ] && [ -x busybox ] && [ -f .config ]; then
  echo "Reusing existing BusyBox build in $SRC (AHURA_REUSE=1)"
else
  make ARCH=arm64 allnoconfig >/dev/null
  # Keep the all-no .config (every symbol is explicitly "is not set") and override
  # only the symbols listed in config.fragment. oldconfig then resolves dependencies
  # and leaves every unlisted optional feature disabled.
  while IFS= read -r line; do
    case "$line" in CONFIG_*=*) ;; *) continue ;; esac
    sym="${line%%=*}"
    grep -v -e "^${sym}=" -e "^# ${sym} " .config > .config.tmp || true
    mv .config.tmp .config
    echo "$line" >> .config
  done < "$FRAGMENT"
  (yes "" || true) | make ARCH=arm64 oldconfig >/dev/null

  # Sanity check that every requested applet really got enabled.
  missing=0
  while read -r sym; do
    [ -z "$sym" ] && continue
    case "$sym" in \#*) continue ;; esac
    if ! grep -q "^CONFIG_${sym}=y" .config; then
      echo "warning: CONFIG_$sym was not enabled (dependency missing?)" >&2
      missing=$((missing + 1))
    fi
  done < "$APPLETS"
  [ "$missing" -eq 0 ] || die "$missing requested applets/features are disabled in .config"

  make clean >/dev/null 2>&1 || true
  if [ "$MODE" = "android" ]; then
    # -Os, section GC at link time, 16 KB ELF segment alignment for Android 15+ 16 KB page devices.
    EXTRA_CFLAGS="-Os -fno-asynchronous-unwind-tables -fno-unwind-tables -ffunction-sections -fdata-sections"
    EXTRA_LDFLAGS="-Wl,--gc-sections -Wl,-z,max-page-size=16384 -Wl,--build-id=sha1"
    make -j"$(nproc)" ARCH=arm64 \
      CC="$CC" HOSTCC="${HOST_CC:-gcc}" STRIP="$STRIP" \
      CFLAGS_EXTRA="$EXTRA_CFLAGS" LDFLAGS="$EXTRA_LDFLAGS" \
      all >"$CACHE/build-$MODE.log" 2>&1 || { tail -30 "$CACHE/build-$MODE.log" >&2; die "BusyBox build failed (see $CACHE/build-$MODE.log)"; }
  else
    make -j"$(nproc)" ARCH=x86_64 \
      CC="$CC" HOSTCC="$CC" STRIP="$STRIP" \
      CFLAGS_EXTRA="-Os" LDFLAGS="" \
      all >"$CACHE/build-$MODE.log" 2>&1 || { tail -30 "$CACHE/build-$MODE.log" >&2; die "host BusyBox build failed (see $CACHE/build-$MODE.log)"; }
  fi
fi

# ---------- verify + package ----------
if [ "$MODE" = "android" ]; then
  DEST="$OUT/arm64-v8a"
  mkdir -p "$DEST"
  cp busybox "$DEST/busybox.unstripped"
  "$STRIP" --strip-all -o "$DEST/busybox" busybox
  chmod 0755 "$DEST/busybox"
  # Verify: AArch64 ELF, Bionic dynamic linker, 16 KB aligned LOAD segments, no glibc symbols.
  file "$DEST/busybox" | grep -q "ARM aarch64" || die "not an ARM64 ELF"
  # (readelf output goes to files first: "readelf | grep -q" would fail under pipefail via SIGPIPE)
  "$READELF" -l "$DEST/busybox" > "$DEST/elf-program-headers.txt"
  "$READELF" -d "$DEST/busybox" > "$DEST/elf-dynamic.txt"
  "$READELF" -V "$DEST/busybox" > "$DEST/elf-versions.txt" 2>/dev/null || true
  grep -q "0x4000" "$DEST/elf-program-headers.txt" || die "LOAD segments are not 16 KB aligned"
  grep -q "program interpreter: /system/bin/linker64" "$DEST/elf-program-headers.txt" || die "not linked against Android Bionic linker"
  grep -q "Shared library: \[libc.so\]" "$DEST/elf-dynamic.txt" || die "not linked against Android Bionic libc"
  if grep -qi "GLIBC_" "$DEST/elf-versions.txt"; then die "binary references glibc symbols"; fi
  # Pack as a native library so Android extracts it into the read-only nativeLibraryDir.
  mkdir -p "$ROOT/app/src/main/jniLibs/arm64-v8a"
  cp "$DEST/busybox" "$ROOT/app/src/main/jniLibs/arm64-v8a/libahura_busybox.so"
  SIZE_BYTES=$(stat -c %s "$DEST/busybox")
  SHA=$(sha256sum "$DEST/busybox" | cut -d' ' -f1)
  cat > "$DEST/build-report.json" <<REPORT
{
  "mode": "android",
  "abi": "arm64-v8a",
  "busyboxVersion": "$VERSION",
  "minApi": $API,
  "source": "https://busybox.net/downloads/busybox-$VERSION.tar.bz2",
  "binary": "runtime/out/arm64-v8a/busybox",
  "packagedAs": "app/src/main/jniLibs/arm64-v8a/libahura_busybox.so",
  "binaryBytes": $SIZE_BYTES,
  "sha256": "$SHA",
  "stripped": true,
  "linkage": "dynamic (Android Bionic /system/bin/linker64)",
  "maxPageSize": 16384
}
REPORT
  echo "ARM64 BusyBox ready: $DEST/busybox ($SIZE_BYTES bytes, sha256 $SHA)"
else
  mkdir -p "$OUT/host"
  cp busybox "$OUT/host/busybox"
  chmod 0755 "$OUT/host/busybox" 2>/dev/null || true
  echo "Host BusyBox ready: $OUT/host/busybox ($(stat -c %s "$OUT/host/busybox") bytes)"
fi
