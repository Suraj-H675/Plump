#pragma once
#include <mgba/gb/interface.h>
#include <mgba/gba/interface.h>
#include <mgba-util/vfs.h>
#include <mgba-util/crc32.h>

// Serializer-only fake cores need the recognized-cartridge API to initialize.
// ROM routing itself is verified separately with the actual pinned library.
extern "C" VFile* VFileFromConstMemory(const void*, size_t) {
    auto* result = new VFile{};
    result->close = [](VFile* file) { delete file; return true; };
    return result;
}
extern "C" bool GBIsROM(VFile*) { return false; }
extern "C" bool GBAIsROM(VFile*) { return true; }
extern "C" uint32_t doCrc32(const void*, size_t) { return 0; }
extern "C" bool GBOverrideFind(const Configuration*, GBCartridgeOverride*) { return false; }
