cmake_minimum_required(VERSION 3.22.1)
project(mgc_eis_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(MGC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/mgc_eis_reconstruction)
add_library(mgc_eis_native SHARED
    mgc_eis_reconstruction_jni.cpp
    ${MGC_DIR}/mgc_eis_reconstruction.cpp
    ${MGC_DIR}/mgc_type18_engine.cpp
    ${MGC_DIR}/mgc_type18_gyro.cpp
    ${MGC_DIR}/mgc_type18_lookahead.cpp
    ${MGC_DIR}/mgc_type18_projection.cpp
)
target_include_directories(mgc_eis_native PRIVATE ${MGC_DIR})
target_compile_options(mgc_eis_native PRIVATE -O2 -fno-fast-math -ffp-contract=off)
target_link_libraries(mgc_eis_native PRIVATE log)
