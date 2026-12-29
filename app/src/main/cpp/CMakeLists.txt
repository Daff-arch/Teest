cmake_minimum_required(VERSION 3.22.1)
project(triplelink C)

set(LIBMGBA_ONLY ON)
add_subdirectory(mgba)

add_library(triplelink SHARED native.c)
target_include_directories(triplelink PRIVATE mgba/include)
target_link_libraries(triplelink mgba)
