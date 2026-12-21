cmake_minimum_required(VERSION 3.22.1)
project("hasselbled-eis-plus")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(MGC_EIS_RECONSTRUCTION_DIR "${CMAKE_CURRENT_SOURCE_DIR}/mgc_eis_reconstruction")
include_directories(${MGC_EIS_RECONSTRUCTION_DIR})

add_library(my-native-lib SHARED
    mgc_eis_reconstruction_jni.cpp
    "${MGC_EIS_RECONSTRUCTION_DIR}/mgc_eis_reconstruction.cpp"
    "${MGC_EIS_RECONSTRUCTION_DIR}/mgc_type18_engine.cpp"
    "${MGC_EIS_RECONSTRUCTION_DIR}/mgc_type18_gyro.cpp"
    "${MGC_EIS_RECONSTRUCTION_DIR}/mgc_type18_lookahead.cpp"
    "${MGC_EIS_RECONSTRUCTION_DIR}/mgc_type18_projection.cpp"
)

# Keep gyro integration and homography arithmetic deterministic across frames.
target_compile_options(my-native-lib PRIVATE -O2 -fno-fast-math -ffp-contract=off)
target_link_libraries(my-native-lib log)
