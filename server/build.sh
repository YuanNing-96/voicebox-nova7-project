#!/bin/sh
# Build the VoiceBox C++ server for Android arm64 (bionic) with the NDK.
#
# Needs:
#   - Android NDK r26d (set ANDROID_NDK_HOME)
#   - sherpa-onnx 2.0.4 C API sources: SHERPA_ONNX_DIR (contains sherpa-onnx/c-api/c-api.h)
#   - sherpa-onnx C API libs at link time: SHERPA_LIB_DIR
#     (libsherpa-onnx-c-api.so, libonnxruntime.so — these already live in
#      /opt/voicebox-server/lib on the device)
#
# Usage:  ANDROID_NDK_HOME=/path/to/ndk SHERPA_ONNX_DIR=/path/to/sherpa-onnx-2.0.4 \
#         SHERPA_LIB_DIR=/opt/voicebox-server/lib ./build.sh
set -eu

HERE=$(cd "$(dirname "$0")" && pwd)
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
[ -n "$NDK" ] || { echo "set ANDROID_NDK_HOME (NDK r26d)" >&2; exit 1; }
SHERPA_SRC="${SHERPA_ONNX_DIR:-/opt/voicebox-build/sherpa-onnx-2.0.4}"
SHERPA_LIB="${SHERPA_LIB_DIR:-/opt/voicebox-server/lib}"
CXX="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android31-clang++"

"$CXX" -O2 -std=c++17 -I "$SHERPA_SRC" "$HERE/voicebox-server.cpp" \
  -L "$SHERPA_LIB" -lsherpa-onnx-c-api -lonnxruntime \
  -o "$HERE/voicebox-server"

ls -l "$HERE/voicebox-server"
echo "built. copy it to the device as /opt/voicebox-server/voicebox-server (see scripts/install.sh)"
