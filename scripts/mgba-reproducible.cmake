# Included by mGBA's project() with its Android toolchain already resolved.
# Keep useful debug information without embedding the builder's local paths.
if(NOT CMAKE_VERSION MATCHES "^3\\.22\\.1($|-)" OR NOT CMAKE_ANDROID_NDK)
    message(FATAL_ERROR "Expected Android SDK CMake 3.22.1 and its NDK toolchain")
endif()
add_compile_options(
    "-ffile-prefix-map=${CMAKE_SOURCE_DIR}=/plump/mgba/source"
    "-ffile-prefix-map=${CMAKE_BINARY_DIR}=/plump/mgba/build"
    "-ffile-prefix-map=${CMAKE_ANDROID_NDK}=/plump/android-ndk"
    "-fdebug-compilation-dir=/plump/mgba/build"
)
