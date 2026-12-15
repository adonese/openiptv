cmake_minimum_required(VERSION 3.22.1)
project(openiptv_titles LANGUAGES CXX)

add_library(openiptv_titles SHARED native_title_parser.cpp)
target_compile_features(openiptv_titles PRIVATE cxx_std_17)
target_compile_options(openiptv_titles PRIVATE -Wall -Wextra -Werror -fvisibility=hidden)
# The Gradle Android toolchain selects NDK 29, android-23 and c++_static. The
# parser has no Android-framework or third-party dependencies.
if(NOT ANDROID)
    find_package(JNI REQUIRED)
    target_include_directories(openiptv_titles PRIVATE ${JNI_INCLUDE_DIRS})
endif()
