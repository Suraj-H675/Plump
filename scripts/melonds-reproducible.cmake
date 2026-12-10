# Included immediately after the pinned frontend's top-level project().
if (NOT CMAKE_VERSION MATCHES "^3\\.22\\.1($|-)" OR NOT ANDROID OR
    NOT ANDROID_ABI STREQUAL "arm64-v8a" OR NOT ANDROID_PLATFORM STREQUAL "android-26" OR
    NOT CMAKE_BUILD_TYPE STREQUAL "Release")
    message(FATAL_ERROR "Unexpected melonDS Android build profile")
endif()
# Apply only to frontend/dependency targets, never to CMake's compiler probes.
set(plump_ds_launcher
    bash "${CMAKE_CURRENT_LIST_DIR}/melonds-compile-source.sh"
    "${CMAKE_BINARY_DIR}" "${CMAKE_SOURCE_DIR}" "${FETCHCONTENT_BASE_DIR}")
set(CMAKE_C_COMPILER_LAUNCHER "${plump_ds_launcher}")
set(CMAKE_CXX_COMPILER_LAUNCHER "${plump_ds_launcher}")
add_compile_options(
    "-ffile-prefix-map=${CMAKE_SOURCE_DIR}=/plump/ds/source"
    "-ffile-prefix-map=${CMAKE_BINARY_DIR}=/plump/ds/build"
    "-ffile-prefix-map=${FETCHCONTENT_BASE_DIR}=/plump/ds/deps"
    "-ffile-prefix-map=${CMAKE_ANDROID_NDK}=/plump/android-ndk"
    "-fdebug-compilation-dir=/plump/ds/build"
)
# The frontend and core must use the same release IPO setting. A failed
# cross-compile probe must not silently produce a different library.
function(plump_require_ds_ipo)
    foreach(target IN ITEMS core melondsds_libretro)
        get_target_property(enabled ${target} INTERPROCEDURAL_OPTIMIZATION_RELEASE)
        if(NOT enabled)
            message(FATAL_ERROR "Pinned Android release requires IPO on ${target}")
        endif()
    endforeach()
endfunction()
cmake_language(DEFER CALL plump_require_ds_ipo)
