cmake_minimum_required(VERSION 3.22)
project(ahura_proc C)

# Builds libahura_proc.so, the JNI helper of the Ahura Mini Runtime executor.
#
# The reference build does NOT need CMake: scripts/build-runtime.sh calls the NDK
# clang driver directly so the build works without an extra SDK package.
# This file is provided for users who prefer the NDK CMake toolchain:
#
#   cmake -S native -B native/build -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake \
#         -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26
#   cmake --build native/build
#
# The resulting libahura_proc.so must be copied to app/src/main/jniLibs/arm64-v8a/.

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

add_library(ahura_proc SHARED src/ahura_proc.c)
target_compile_options(ahura_proc PRIVATE -Os -Wall -Wextra -Werror=implicit-function-declaration)
target_link_options(ahura_proc PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384 -Wl,--build-id=sha1)
target_link_libraries(ahura_proc PRIVATE log)

# Host build of the same JNI library for JVM unit tests (scripts/test-host.sh):
#   cmake -S native -B native/host/build -DAHURA_HOST_BUILD=ON -DJAVA_HOME_INCLUDE=...
option(AHURA_HOST_BUILD "Build libahura_proc.so for the host JVM tests" OFF)
if(AHURA_HOST_BUILD)
  target_include_directories(ahura_proc PRIVATE ${JAVA_HOME_INCLUDE} ${JAVA_HOME_INCLUDE}/linux)
  target_link_libraries(ahura_proc PRIVATE)
  target_compile_options(ahura_proc PRIVATE -fPIC)
endif()
