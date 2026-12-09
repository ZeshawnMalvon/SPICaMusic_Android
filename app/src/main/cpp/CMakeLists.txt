cmake_minimum_required(VERSION 3.22.1)

project(jsplugin LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ── QuickJS-NG 核心（MIT）────────────────────────────────────────────────
# 只用解释器所需的最小集合：引擎、正则、Unicode、浮点转字符串。
add_library(quickjs STATIC
    quickjs/quickjs.c
    quickjs/libregexp.c
    quickjs/libunicode.c
    quickjs/dtoa.c
)

target_include_directories(quickjs PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/quickjs)

target_compile_definitions(quickjs PRIVATE
    CONFIG_VERSION="0.14.0"
)

# 优化体积与调用开销；不导出内部符号，避免和播放器的原生库冲突
target_compile_options(quickjs PRIVATE
    -O2
    -fvisibility=hidden
    -fno-math-errno
)

# ── JNI 桥 ───────────────────────────────────────────────────────────────
add_library(jsplugin SHARED
    jsplugin_bridge.cpp
)

target_link_libraries(jsplugin
    quickjs
    android
    log
)

target_compile_options(jsplugin PRIVATE
    -O2
    -fvisibility=hidden
    -fexceptions
)
