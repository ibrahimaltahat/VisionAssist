cmake_minimum_required(VERSION 3.22.1)

project("visionassist_yolo" LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(ncnn_DIR "${CMAKE_CURRENT_SOURCE_DIR}/ncnn/${ANDROID_ABI}/lib/cmake/ncnn")
find_package(ncnn REQUIRED)

add_library(visionassist_yolo SHARED
    yolo_ncnn_jni.cpp
)

target_link_libraries(visionassist_yolo
    PRIVATE
        ncnn
        android
        log
)
