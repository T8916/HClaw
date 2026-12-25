cmake_minimum_required(VERSION 3.18)
project(hclaw_llama CXX C)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT DEFINED LLAMA_SRC)
    message(FATAL_ERROR "需要 -DLLAMA_SRC=<llama.cpp 源码目录>")
endif()

# ---- 只编译 llama.cpp 核心静态库, 关掉所有用不到的东西 ----
set(BUILD_SHARED_LIBS        OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS        OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS        OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES     OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP          OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD         OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL            OFF CACHE BOOL "" FORCE)
set(LLAMA_USE_PREBUILT_UI    OFF CACHE BOOL "" FORCE)
set(LLAMA_USE_SYSTEM_GGML    OFF CACHE BOOL "" FORCE)

set(GGML_OPENMP              OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE              OFF CACHE BOOL "" FORCE)
set(GGML_LTO                 OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE              OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL          OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS    OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE           OFF CACHE BOOL "" FORCE)
set(GGML_BLAS                OFF CACHE BOOL "" FORCE)
set(GGML_CUDA                OFF CACHE BOOL "" FORCE)
# v0.5.0: 通用 GPU 推理后端 (Vulkan: 高通 Adreno + 联发科 Mali 均支持)
# 着色器依赖 (shaderc/glslang/spirv) 由 build-native.sh 通过 GGML_VULKAN_SHADERC_SOURCE_DIR 指向本地源码树
set(GGML_VULKAN              ON  CACHE BOOL "" FORCE)
set(GGML_VULKAN_SHADERC_SHARED OFF CACHE BOOL "" FORCE)
# OpenCL 备选后端 (Adreno 上绕开部分机型 Vulkan 驱动 shader 链接失败)
# 通过 -DHCLAW_OPENCL=ON 开启; 需 NDK sysroot 内预置 OpenCL Headers + ICD Loader
option(HCLAW_OPENCL "Build ggml-opencl backend for Adreno/Mali fallback" OFF)
option(HCLAW_OPENCL_ADRENO_KERNELS "Use Adreno-specific OpenCL kernels (disable for Mali)" ON)
set(GGML_OPENCL              ${HCLAW_OPENCL} CACHE BOOL "" FORCE)
set(GGML_OPENCL_USE_ADRENO_KERNELS ${HCLAW_OPENCL_ADRENO_KERNELS} CACHE BOOL "" FORCE)
set(GGML_RPC                 OFF CACHE BOOL "" FORCE)
set(GGML_CPU_REPACK          ON  CACHE BOOL "" FORCE)
set(GGML_ALL_WARNINGS        OFF CACHE BOOL "" FORCE)
set(LLAMA_ALL_WARNINGS       OFF CACHE BOOL "" FORCE)

add_subdirectory(${LLAMA_SRC} ${CMAKE_BINARY_DIR}/llama EXCLUDE_FROM_ALL)

add_library(hclaw_llama SHARED llama_jni.cpp)
target_compile_definitions(hclaw_llama PRIVATE HCLAW_ABI="${ANDROID_ABI}")
if(GGML_VULKAN)
    target_compile_definitions(hclaw_llama PRIVATE HCLAW_HAS_VULKAN=1)
endif()
if(GGML_OPENCL)
    target_compile_definitions(hclaw_llama PRIVATE HCLAW_HAS_OPENCL=1)
endif()
target_include_directories(hclaw_llama PRIVATE
    ${LLAMA_SRC}/include
    ${LLAMA_SRC}/ggml/include
)
target_link_libraries(hclaw_llama PRIVATE llama log)
set_target_properties(hclaw_llama PROPERTIES
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON
)
# 静态链接的 llama/ggml 符号不导出, 只留 JNI 入口; gc-sections 减小体积
target_link_options(hclaw_llama PRIVATE
    # Android 15/16 的 16KB 页大小设备 (新旗舰常见) 需要 16KB 对齐, 否则原生库可能加载失败
    "-Wl,-z,max-page-size=16384"
    "-Wl,--gc-sections"
    "-Wl,--exclude-libs,ALL"
    "-Wl,--strip-all"
)
