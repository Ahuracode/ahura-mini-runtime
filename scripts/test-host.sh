#!/usr/bin/env bash
# Run every test that can run on the x86_64 host without an Android device:
#   1. host BusyBox (same config as the ARM64 build)
#   2. host JNI helper (same native/src/ahura_proc.c, glibc + JDK headers)
#   3. shell tests in workspace/tests against the host BusyBox
#   4. JVM unit tests (executor, guarded executor, policy, logger, workspace, agent tools)
#
# Environment: JAVA_HOME (or java on PATH), ANDROID_HOME (for the Android Gradle Plugin).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
die() { echo "error: $*" >&2; exit 1; }

# ---------- JAVA ----------
if [ -z "${JAVA_HOME:-}" ]; then
  for c in /tmp/tc/jdk "$HOME"/.sdkman/candidates/java/current /usr/lib/jvm/java-17-openjdk-amd64 "/Applications/Android Studio.app/Contents/jbr/Contents/Home"; do
    [ -x "$c/bin/javac" ] && export JAVA_HOME="$c" && break
  done
fi
[ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ] || die "JDK 17 not found. Set JAVA_HOME."
export PATH="$JAVA_HOME/bin:$PATH"

# ---------- 1. host BusyBox ----------
if [ ! -x runtime/out/host/busybox ] || [ "${FORCE_BUSYBOX:-0}" = "1" ]; then
  scripts/build-busybox.sh --host
fi
echo "host busybox: $(stat -c %s runtime/out/host/busybox) bytes"

# ---------- 2. host JNI helper ----------
mkdir -p native/host/build
gcc -shared -fPIC -O2 -Wall -Wextra -Werror=implicit-function-declaration \
  -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
  native/src/ahura_proc.c -o native/host/build/libahura_proc.so
echo "host JNI helper: $(stat -c %s native/host/build/libahura_proc.so) bytes"

# ---------- 3. shell tests ----------
AHURA_BUSYBOX="$ROOT/runtime/out/host/busybox" bash workspace/tests/run-all.sh

# ---------- 4. JVM unit tests ----------
[ -n "${ANDROID_HOME:-}" ] || export ANDROID_HOME=/tmp/tc/sdk
./gradlew --no-daemon :app:testDebugUnitTest "$@"
