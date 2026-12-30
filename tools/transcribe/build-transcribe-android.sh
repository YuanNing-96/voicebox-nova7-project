#!/usr/bin/env bash
# Build transcribe-cli (ggml, Vulkan) for Android arm64 on a fast x86_64 host.
# Source already contains the Vulkan-1.1 shim patches (see transcribe-vulkan11.patch).
#
# Requirements on the build host:
#   - cmake >= 3.20, a C++17 host compiler (gcc/clang)
#   - glslc (shaderc) on PATH                (Debian: apt install glslc)
#   - Vulkan headers WITH vulkan.hpp         (Debian: apt install libvulkan-dev)
#   - SPIRV-Headers CMake config             (Debian: apt install spirv-headers)
#   - Android NDK r26d (set ANDROID_NDK_HOME)
#
# Usage:
#   ANDROID_NDK_HOME=/path/to/android-ndk-r26d ./build-transcribe-android.sh
# Optional env:
#   VULKAN_INCLUDE_DIR=/usr/include  SPIRV_HEADERS_DIR=/usr/share/cmake/SPIRV-Headers
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="${SRC:-$HERE/transcribe-src}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
[ -n "$NDK" ] || { echo "ERROR: set ANDROID_NDK_HOME to NDK r26d"; exit 1; }
CMAKE="${CMAKE:-cmake}"
GLSLC="${GLSLC:-$(command -v glslc || true)}"
[ -n "$GLSLC" ] || { echo "ERROR: glslc not found"; exit 1; }
VULKAN_INC="${VULKAN_INCLUDE_DIR:-/usr/include}"
SPIRV_DIR="${SPIRV_HEADERS_DIR:-}"
if [ -z "$SPIRV_DIR" ]; then
  for d in /usr/share/cmake/SPIRV-Headers /usr/lib/x86_64-linux-gnu/cmake/SPIRV-Headers \
           /usr/lib/cmake/SPIRV-Headers /usr/local/share/cmake/SPIRV-Headers; do
    if [ -f "$d/SPIRV-HeadersConfig.cmake" ]; then SPIRV_DIR="$d"; break; fi
  done
fi
[ -n "$SPIRV_DIR" ] || { echo "ERROR: SPIRV-Headers CMake config not found"; exit 1; }

BUILD="$SRC/build-android"
rm -rf "$BUILD"
"$CMAKE" -S "$SRC" -B "$BUILD" -G "Unix Makefiles" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31 -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release -DTRANSCRIBE_VULKAN=ON -DTRANSCRIBE_BUILD_TESTS=OFF \
  -DTRANSCRIBE_BUILD_EXAMPLES=ON -DTRANSCRIBE_BUILD_TOOLS=OFF \
  -DVulkan_INCLUDE_DIR="$VULKAN_INC" \
  -DVulkan_LIBRARY="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/31/libvulkan.so" \
  -DVulkan_GLSLC_EXECUTABLE="$GLSLC" \
  -DSPIRV-Headers_DIR="$SPIRV_DIR"

"$CMAKE" --build "$BUILD" -j"$(nproc)"
ls -la "$BUILD/bin/transcribe-cli"
echo "OK: $BUILD/bin/transcribe-cli"
