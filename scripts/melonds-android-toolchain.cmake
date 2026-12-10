# CMake 3.22's whole-project IPO check re-reads the toolchain without
# forwarding the outer Android ABI/API. Pin the probe and real build alike.
set(ANDROID_ABI arm64-v8a)
set(ANDROID_PLATFORM android-26)
set(CMAKE_ANDROID_NDK_VERSION "28.2.13676358")
include("$ENV{ANDROID_NDK_ROOT}/build/cmake/android.toolchain.cmake")
