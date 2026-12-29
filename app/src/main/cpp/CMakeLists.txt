cmake_minimum_required(VERSION 3.22.1)
project(triplelink C)

set(LIBMGBA_ONLY ON)
add_subdirectory(mgba)

add_library(triplelink SHARED native.c)
target_include_directories(triplelink PRIVATE mgba/include ${CMAKE_CURRENT_BINARY_DIR}/mgba/include)
target_compile_definitions(triplelink PRIVATE $<TARGET_PROPERTY:mgba,COMPILE_DEFINITIONS>)
target_link_libraries(triplelink mgba jnigraphics)
