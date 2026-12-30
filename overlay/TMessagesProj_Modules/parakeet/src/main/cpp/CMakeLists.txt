cmake_minimum_required(VERSION 3.16)
project(tgparakeet C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE OFF CACHE BOOL "" FORCE)
if (ANDROID)
    # Cortex-A76 and newer (Snapdragon 732G too): ParakeetAsr checks the CPU before it loads the library.
    set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
endif ()

add_subdirectory(whisper.cpp EXCLUDE_FROM_ALL)

add_library(tgparakeet_engine STATIC engine.cpp)
target_include_directories(tgparakeet_engine PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(tgparakeet_engine PUBLIC parakeet)

if (ANDROID)
    add_library(tgparakeet SHARED jni.cpp)
    target_link_libraries(tgparakeet PRIVATE tgparakeet_engine log)
    target_link_options(tgparakeet PRIVATE
            "-Wl,-z,max-page-size=16384" "-Wl,--gc-sections" "-Wl,--exclude-libs,ALL")
else ()
    # the same engine on a computer: test/run.sh and the CI check it with a real recording
    add_executable(tgparakeet_test ${CMAKE_CURRENT_SOURCE_DIR}/host_test.cpp)
    target_link_libraries(tgparakeet_test PRIVATE tgparakeet_engine)
endif ()
