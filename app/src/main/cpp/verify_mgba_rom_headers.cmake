# Public classifier ABI from the mGBA revision pinned in build-mgba-arm64.sh.
# Read the exact dependency closure; don't substitute local copies of VFile.
if(NOT DEFINED PLUMP_MGBA_INCLUDE)
    set(PLUMP_MGBA_INCLUDE "${CMAKE_CURRENT_LIST_DIR}/../../../build/upstream/mgba-source/include")
endif()
set(mgba_rom_headers
    "mgba/gb/interface.h=d05aba7831b1260619a0fe3dfa30b9e878c118abeb6c914fd99525fad01ef88d"
    "mgba/gba/interface.h=d75c2c6bdcef009197252dcfbe059ae61084b137eeab677f818a837e3226038d"
    "mgba/core/interface.h=da6ea4e344c46be5943859a24c0149c12a803b3e951c07140cc795cab09651de"
    "mgba/core/timing.h=0bc98ea66ded4856a258786dc19c3c2a6e19cf4c1046211b93d9304729aa1915"
    "mgba-util/vfs.h=4c829529f21c424196b4d1efe25ce11227312437cf1aa5028cae94a741bf6656"
    "mgba-util/crc32.h=7499f24933d0334fb19704c759b134a4f83705f9e8bab3003d8f08feb1db9c00"
    "mgba-util/common.h=ec13354a050e4a7432232214b9991dd74000980ab2b8949389af0871cc1b799f"
    "mgba-util/dllexports.h=96871f8861195f4ff9fedd861ff07ed5b0a10a0e7642d6a780a8221cafd163d4"
    "mgba-util/image.h=203d64c14d479da4bca33c0343f4efa76e2870483158fc0c8ad9e1fc4ebef7b9"
    "mgba-util/geometry.h=a0f1ac2eaa0a38e101ed95c5c17e2ca079c15e953f438757cdfdfe59a41a4668"
    "mgba-util/vector.h=ae8d9ed36475bda93ab3d2ff581163cedd289b2275c5254b76ba9e4285696375")
foreach(entry IN LISTS mgba_rom_headers)
    string(REPLACE "=" ";" pair "${entry}")
    list(GET pair 0 header)
    list(GET pair 1 expected)
    set(path "${PLUMP_MGBA_INCLUDE}/${header}")
    if(NOT EXISTS "${path}" OR IS_DIRECTORY "${path}")
        message(FATAL_ERROR "Missing pinned mGBA header ${header}; rerun scripts/build-mgba-arm64.sh after :app:clean")
    endif()
    if(NOT CMAKE_SCRIPT_MODE_FILE)
        set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${path}")
    endif()
    file(SHA256 "${path}" actual)
    if(NOT actual STREQUAL expected)
        message(FATAL_ERROR "Pinned mGBA header identity mismatch: ${header}")
    endif()
endforeach()
