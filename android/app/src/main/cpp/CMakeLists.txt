cmake_minimum_required(VERSION 3.22.1)
project(whale_dsp_rack LANGUAGES C CXX)

find_package(oboe REQUIRED CONFIG)

add_library(whale_dsp SHARED
    whale_dsp_jni.cpp
    whale_rack_pro_jni.cpp
    cpu_pin.cpp
    whale_audio_hotpath.cpp
    whale_audio_hotpath_jni.cpp
    whale_g0_stage.cpp
    whale_g0_half.cpp
    whale_g0_jni.cpp
    whale_decoder.cpp
    whale_decoder_half.cpp
    whale_decoder_jni.cpp
    whale_spectrum_jni.cpp
    whale_stream_ear_jni.cpp
)
add_library(oboe_audio_engine SHARED oboe_audio_engine.cpp)

set_target_properties(whale_dsp PROPERTIES OUTPUT_NAME whale_dsp)

foreach(target whale_dsp oboe_audio_engine)
    target_compile_features(${target} PRIVATE cxx_std_17)
    target_compile_options(${target} PRIVATE
        -Wall
        -Wextra
        -Wpedantic
        -Wconversion
        -Wshadow
        -march=armv8-a
        -ffunction-sections
        -fdata-sections
    )
    target_link_options(${target} PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)
endforeach()
target_include_directories(whale_dsp PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
# T-122 实时数值热路径，T-130 起机架（whale_dsp_jni.cpp + whale_dsp_rack.hpp）同样处理：
#   -O3                 debug 变体（CI 预览包）默认不优化，逐样本循环会比 Kotlin 还慢，必须显式打开；
#   -ffp-contract=off   禁止把乘加合成 FMA，保证与参考实现逐位一致。不得加 -ffast-math。
set_source_files_properties(whale_dsp_jni.cpp whale_audio_hotpath.cpp whale_audio_hotpath_jni.cpp PROPERTIES
    COMPILE_OPTIONS "-O3;-ffp-contract=off")
# T-205 播放线程上的人声后级：同样的优化与浮点语义。
set_source_files_properties(whale_rack_pro_jni.cpp PROPERTIES COMPILE_OPTIONS "-O3;-ffp-contract=off")
# T-226 两种频谱前端：同样的优化与浮点语义。
set_source_files_properties(whale_spectrum_jni.cpp PROPERTIES COMPILE_OPTIONS "-O3;-ffp-contract=off")
# T-227 流式耳朵的运行时：只按名字打开应用里已有的 libonnxruntime.so，不链接它，也没有新的库。
set_source_files_properties(whale_stream_ear_jni.cpp PROPERTIES COMPILE_OPTIONS "-O3;-ffp-contract=off")
target_link_libraries(whale_dsp PRIVATE ${CMAKE_DL_LIBS})
# T-187 G0 测速桩、T-189 声码器。半精度指令只开给两个 _half 文件，运行时先问芯片支不支持再进去；
# 不写 armv8.2-a：那会连带打开新的原子指令，被链接器挑去给别的文件用，老芯片就崩了。
set_source_files_properties(whale_g0_stage.cpp whale_g0_jni.cpp whale_decoder.cpp whale_decoder_jni.cpp PROPERTIES COMPILE_OPTIONS "-O3;-ffp-contract=off")
set_source_files_properties(whale_g0_half.cpp whale_decoder_half.cpp PROPERTIES COMPILE_OPTIONS "-O3;-ffp-contract=off;-march=armv8-a+fp16")
target_link_libraries(oboe_audio_engine PRIVATE oboe::oboe)

# ---- RNNoise v0.2（官方 Xiph 源码，可复现构建；替代来源不可追溯的预编译 librnnoise.so）----
# 来源 / commit / SHA-256 见 third_party/rnnoise/README.whalevc.md。源文件列表与上游 Makefile.am 的
# RNNOISE_SOURCES 一致；arm64 不需要 x86 RTCD。JNI 桥 rnnoise_jni.c 与库编进同一个 librnnoise.so。
set(RNNOISE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/rnnoise")
add_library(rnnoise SHARED
    rnnoise_jni.c
    ${RNNOISE_DIR}/src/denoise.c
    ${RNNOISE_DIR}/src/rnn.c
    ${RNNOISE_DIR}/src/pitch.c
    ${RNNOISE_DIR}/src/kiss_fft.c
    ${RNNOISE_DIR}/src/celt_lpc.c
    ${RNNOISE_DIR}/src/nnet.c
    ${RNNOISE_DIR}/src/nnet_default.c
    ${RNNOISE_DIR}/src/parse_lpcnet_weights.c
    ${RNNOISE_DIR}/src/rnnoise_data.c
    ${RNNOISE_DIR}/src/rnnoise_tables.c
)
set_target_properties(rnnoise PROPERTIES OUTPUT_NAME rnnoise C_STANDARD 99 C_VISIBILITY_PRESET hidden)
target_include_directories(rnnoise PRIVATE "${RNNOISE_DIR}/include" "${RNNOISE_DIR}/src")
# 与上游 configure 默认一致：RNNOISE_BUILD + DISABLE_DEBUG_FLOAT（关闭 DNN 调试浮点路径）。
target_compile_definitions(rnnoise PRIVATE RNNOISE_BUILD DISABLE_DEBUG_FLOAT)
target_compile_options(rnnoise PRIVATE
    -O2
    -march=armv8-a
    -ffunction-sections
    -fdata-sections
    -Wno-unused-parameter
)
target_link_options(rnnoise PRIVATE
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
    -Wl,--no-undefined
)
target_link_libraries(rnnoise PRIVATE m)
