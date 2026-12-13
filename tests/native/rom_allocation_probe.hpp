#pragma once

#include <jni.h>

#include <cassert>
#include <cstddef>
#include <cstdio>

// This linker wrapper sees allocations in the JNI frontend test binary only.
// The pinned core owns and allocates its own copy inside its shared library.
static size_t observedRomSize = 0;
static void* observedRomAllocation = nullptr;
static bool observedRomReleased = false;
extern "C" void* __real__Znwm(size_t);
extern "C" void __real__ZdlPv(void*) noexcept;
extern "C" void __real__ZdlPvm(void*, size_t) noexcept;
extern "C" void* __wrap__Znwm(size_t size) {
    void* result = __real__Znwm(size);
    if (observedRomSize != 0 && observedRomSize == size) {
        assert(!observedRomAllocation && "one exact native frontend input allocation");
        observedRomAllocation = result;
    }
    return result;
}
static void observeRelease(void* pointer) {
    if (pointer && pointer == observedRomAllocation) {
        observedRomReleased = true;
        observedRomAllocation = nullptr;
    }
}
extern "C" void __wrap__ZdlPv(void* pointer) noexcept {
    observeRelease(pointer);
    __real__ZdlPv(pointer);
}
extern "C" void __wrap__ZdlPvm(void* pointer, size_t size) noexcept {
    observeRelease(pointer);
    __real__ZdlPvm(pointer, size);
}
[[maybe_unused]] static void observeRomCopy(jsize bytes) {
    assert(bytes >= 192 && !observedRomAllocation);
    observedRomSize = static_cast<size_t>(bytes);
    observedRomReleased = false;
}
[[maybe_unused]] static bool romCopyIsReleased() {
    observedRomSize = 0;
    if (observedRomReleased && !observedRomAllocation) return true;
    std::fprintf(stderr, "frontend retained its redundant native ROM allocation after the core opened the cartridge\n");
    return false;
}
