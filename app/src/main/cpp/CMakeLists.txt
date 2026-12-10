cmake_minimum_required(VERSION 3.22.1)
project(plump_host LANGUAGES CXX)
add_library(plump_host SHARED plump_host.cpp)
target_compile_features(plump_host PRIVATE cxx_std_17)
include(verify_mgba_rom_headers.cmake)
target_include_directories(plump_host SYSTEM PRIVATE "${PLUMP_MGBA_INCLUDE}")
target_link_libraries(plump_host PRIVATE android log dl)
add_library(plump_ds_host SHARED nds_host.cpp)
target_compile_features(plump_ds_host PRIVATE cxx_std_17)
target_link_libraries(plump_ds_host PRIVATE android log dl)

# Keep real DWARF symbols and linker-computed build IDs, but not the builder's paths.
foreach(host IN ITEMS plump_host plump_ds_host)
    target_compile_options(${host} PRIVATE
        "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=/plump/jni/source"
        "-ffile-prefix-map=${CMAKE_CURRENT_BINARY_DIR}=/plump/jni/build"
        "-ffile-prefix-map=${CMAKE_ANDROID_NDK}=/plump/android-ndk"
        "-fdebug-compilation-dir=/plump/jni/build")
endforeach()

if(PLUMP_E4M_RUNTIME)
    set(PINNED_MELONDS "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/p4-e4or/core/deps/melonds-src/src")
    set(PINNED_CORE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/p4-e4or/core/proof-link")
    set(PINNED_CORE "${PINNED_CORE_DIR}/libmelondsds_libretro.so")
    file(SHA256 "${PINNED_CORE}" PINNED_HASH)
    if(NOT PINNED_HASH STREQUAL "49b428ed25528a1c67f8ade80097ba4cae217233a3da8beef98c6b77e08e4bbd")
        message(FATAL_ERROR "Runtime proof requires exact accepted ARM64 core")
    endif()
    # This adapter crosses C++ ABI boundaries, unlike the ordinary Libretro host.
    # Pin every upstream header in its actual compiler dependency closure.
    set(PINNED_HEADERS
        "FATIO.h=3e99d3226a6801feef3807cef496256b1831f1ca3fee8324a365ddb17a585bfb"
        "FATStorage.h=34e41c6a0c62cf2660935edd939b5b1bc6558c0587ef5955bdb1e997a67990a6"
        "NDSCart.h=b27be18f96aaae58642a91df9f9c4e490d3bf3b79c56b1c107b8ae946cbee63d"
        "NDSCart/CartCommon.h=63799468c3afdb586a356bc7ba603cf3c87df4080ca4b0888a7e62af7c797e10"
        "NDSCart/CartSD.h=f6b4c7830080eb8e86c44f8dca51fa45c03e6a8fb3930543614e5061e8aebbdf"
        "NDSCart/melonDLDI.h=38e23bdfb91db7528be9759fe768ff7bb00f4676c21a1cf34b199a333cbeb712"
        "NDS_Header.h=67ba350663e977df52d7a8dc96db8b0f5a81dc9e24dab5150afa12664ef44709"
        "Platform.h=d87135c85e60a9fa0adf2ce66eefdf77d37c225d80687ef976e3b98c62356083"
        "ROMList.h=be8cbd7915e5320de7140dca4ea9d4f796b71fc5c0ca909ef1af9d9616ead97a"
        "Savestate.h=396bd3734ef4e96ded07b70925f1e67f1b14ad36448c82c732a82aa345045b4b"
        "Utils.h=52744d27a6ef63571b4110f035c0dc72bef9e04a8c71a4483fbd96cc740baf3f"
        "fatfs/ff.h=4b08fb7b639e081ffe644f8bd180dafff43f95c640c5dfea82048d10b0958158"
        "fatfs/ffconf.h=569f6924c7f6fdf0c1c1d08cc37886bd971d9f3028cc67b73a944f973b653362"
        "types.h=a6ff1d964bbc9d83bbf516646feb97e8c5b1814f4f4a110dfb756b7925a04385"
    )
    foreach(ENTRY IN LISTS PINNED_HEADERS)
        string(REPLACE "=" ";" PAIR "${ENTRY}")
        list(GET PAIR 0 HEADER)
        list(GET PAIR 1 EXPECTED)
        file(SHA256 "${PINNED_MELONDS}/${HEADER}" ACTUAL)
        if(NOT ACTUAL STREQUAL EXPECTED)
            message(FATAL_ERROR "Runtime proof header identity mismatch: ${HEADER}")
        endif()
    endforeach()
    add_library(plump_ds_proof SHARED ds_runtime_proof_jni.cpp)
    target_compile_features(plump_ds_proof PRIVATE cxx_std_17)
    target_include_directories(plump_ds_proof PRIVATE "${PINNED_MELONDS}")
    target_link_directories(plump_ds_proof PRIVATE "${PINNED_CORE_DIR}")
    target_link_libraries(plump_ds_proof PRIVATE "-lmelondsds_libretro" log)
endif()
