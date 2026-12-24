cmake_minimum_required(VERSION 3.22.1)

project(visiondetection)

set(ncnn_DIR "${CMAKE_CURRENT_SOURCE_DIR}/ncnn/${ANDROID_ABI}/lib/cmake/ncnn")

find_package(ncnn REQUIRED)

add_library(
        vision_native
        SHARED
        ncnn_detector.cpp
)

target_link_libraries(
        vision_native
        ncnn
        android
        log
)