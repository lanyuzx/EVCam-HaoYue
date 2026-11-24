cmake_minimum_required(VERSION 3.22.1)
project(evs_yuv C)

add_library(evs_yuv SHARED evs_yuv_jni.c)

target_compile_options(evs_yuv PRIVATE
        -O3
        -ffast-math
        -Wall
        -Wextra)

target_link_libraries(evs_yuv log)
