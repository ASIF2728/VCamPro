cmake_minimum_required(VERSION 3.22.1)
project(vcamcore C)

add_library(vcamcore SHARED v4l2.c yuv.c)

target_compile_options(vcamcore PRIVATE -O2 -Wall)
target_link_libraries(vcamcore PRIVATE log)
