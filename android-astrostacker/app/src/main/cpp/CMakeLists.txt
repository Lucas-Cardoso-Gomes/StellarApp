cmake_minimum_required(VERSION 3.22.1)
project(astrostacker LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

if(NOT DEFINED OpenCV_DIR OR OpenCV_DIR STREQUAL "")
    message(FATAL_ERROR
        "OpenCV_DIR is not set. Configure opencv.sdk.dir=/path/to/OpenCV-android-sdk/sdk/native/jni "
        "in android-astrostacker/local.properties or gradle.properties.")
endif()

find_package(OpenCV REQUIRED core imgproc imgcodecs calib3d features2d video)

add_library(astrostacker_native SHARED
    raw_demosaic.cpp
    star_align.cpp
    sigma_stacker.cpp
    stretch_export.cpp
    npu_calibrator.cpp
    multi_cam_fusion.cpp
    jni_bridge.cpp
)

target_include_directories(astrostacker_native PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${OpenCV_INCLUDE_DIRS}
)

target_compile_options(astrostacker_native PRIVATE
    -O3
    -Wall
    -Wextra
)

find_library(log-lib log)

target_link_libraries(astrostacker_native
    ${OpenCV_LIBS}
    ${log-lib}
    ${CMAKE_DL_LIBS}
)
