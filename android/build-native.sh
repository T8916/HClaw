#!/usr/bin/env bash
# 编译端侧推理库 libhclaw_llama.so (llama.cpp 静态链接 + JNI 封装)
# 用法: android/build-native.sh [abi...]   默认 arm64-v8a x86_64
#
# 注意: 本工作区路径含中文, NDK 的 clang 在中文路径下 spawn 链接器会失败
# (unspecified system_category error), 所以统一通过 C:/hclaw-build 下的
# 目录联结点 (junction, 纯 ASCII 路径) 来编译, 产物再拷回 android/app/src/main/jniLibs。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NATIVE_DIR="$ROOT/android/native"
LLAMA_SRC="${LLAMA_SRC:-$ROOT/.tools/llama-src2}"
NDK="${ANDROID_NDK_HOME:-$ROOT/.tools/ndk/android-ndk-r27c}"
JNILIBS="$ROOT/android/app/src/main/jniLibs"
ABIS="${*:-arm64-v8a x86_64}"
STAGE="${HCLAW_STAGE:-/c/hclaw-build}"
# v0.22.0: 默认编入 Adreno OpenCL 备选后端 (v0.18.6+ 发布包均带 OpenCL),
# 避免只跑 build-native.sh 时静默丢掉「通用 GPU · OpenCL」档。
OPENCL="${HCLAW_OPENCL:-ON}"

mkdir -p "$STAGE"

# 建立 ASCII 路径联结点 (已存在则跳过)
link_dir() {
  local dst="$1" src="$2"
  if [ ! -e "$dst" ]; then
    local dw sw
    dw="$(cygpath -w "$dst")"
    sw="$(cygpath -w "$src")"
    powershell.exe -NoProfile -Command "New-Item -ItemType Junction -Path '$dw' -Target '$sw' | Out-Null"
  fi
}

link_dir "$STAGE/ndk" "$NDK"
link_dir "$STAGE/llama" "$LLAMA_SRC"
link_dir "$STAGE/cmake" "$ROOT/.tools/cmake"
link_dir "$STAGE/native" "$NATIVE_DIR"

CMAKE="$STAGE/cmake/bin/cmake.exe"
NINJA="$STAGE/cmake/bin/ninja.exe"
TOOLCHAIN="$STAGE/ndk/build/cmake/android.toolchain.cmake"

# 必须在 ASCII 工作目录下调用 cmake (中文 cwd 会导致其子进程以 127 退出)
cd "$STAGE"

for ABI in $ABIS; do
  BUILD="$STAGE/build/$ABI"
  echo "==== build $ABI ===="
  "$CMAKE" -G Ninja \
    -S "$(cygpath -m "$STAGE/native")" -B "$(cygpath -m "$BUILD")" \
    -DCMAKE_MAKE_PROGRAM="$(cygpath -m "$NINJA")" \
    -DCMAKE_TOOLCHAIN_FILE="$(cygpath -m "$TOOLCHAIN")" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM=android-28 \
    -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release \
    -DLLAMA_SRC="$(cygpath -m "$STAGE/llama")" \
    -DHCLAW_OPENCL="$OPENCL" \
    -DHCLAW_OPENCL_ADRENO_KERNELS="${HCLAW_OPENCL_ADRENO_KERNELS:-ON}" \
    -DGGML_VULKAN=ON \
    -DGGML_VULKAN_SHADERC_SOURCE_DIR="$(cygpath -m "$STAGE/vk-shaderc-src")" \
    -DGGML_VULKAN_SHADERS_GEN_TOOLCHAIN="$(cygpath -m "$STAGE/zig-toolchain.cmake")"
  "$CMAKE" --build "$(cygpath -m "$BUILD")" --target hclaw_llama -j 8
  mkdir -p "$JNILIBS/$ABI"
  cp "$BUILD/libhclaw_llama.so" "$JNILIBS/$ABI/libhclaw_llama.so"
  ls -la "$JNILIBS/$ABI/libhclaw_llama.so"
  echo "==== done $ABI ===="
done
