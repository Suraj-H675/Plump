#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include "pcm_drain.hpp"
#include "rgb565_blit.hpp"
#include <mgba/gb/interface.h>
#include <mgba/gba/interface.h>
#include <mgba-util/vfs.h>
#include <mgba-util/crc32.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <limits>
#include <mutex>
#include <new>
#include <string>
#include <vector>

// The Libretro ABI is defined by libretro.h (https://github.com/libretro/libretro-common).
// Only its public ABI declarations needed by this narrow frontend are repeated here.
namespace {
struct GameInfo { const char* path; const void* data; size_t size; const char* meta; };
struct Geometry { unsigned baseWidth, baseHeight, maxWidth, maxHeight; float aspect; };
struct Timing { double fps, sampleRate; };
struct AvInfo { Geometry geometry; Timing timing; };
using Env = bool (*)(unsigned, void*);
using Video = void (*)(const void*, unsigned, unsigned, size_t);
using Audio = void (*)(int16_t, int16_t);
using AudioBatch = size_t (*)(const int16_t*, size_t);
using Poll = void (*)();
using Input = int16_t (*)(unsigned, unsigned, unsigned, unsigned);
using SerializeSize = size_t (*)();
using Serialize = bool (*)(void*, size_t);
using Unserialize = bool (*)(const void*, size_t);
using ApiVersion = unsigned (*)();

struct CoreApi {
    void* handle = nullptr;
    void (*setEnvironment)(Env) = nullptr;
    void (*setVideo)(Video) = nullptr;
    void (*setAudio)(Audio) = nullptr;
    void (*setAudioBatch)(AudioBatch) = nullptr;
    void (*setPoll)(Poll) = nullptr;
    void (*setInput)(Input) = nullptr;
    void (*init)() = nullptr;
    void (*deinit)() = nullptr;
    bool (*load)(const GameInfo*) = nullptr;
    void (*unload)() = nullptr;
    void (*run)() = nullptr;
    void (*reset)() = nullptr;
    void (*avInfo)(AvInfo*) = nullptr;
    void* (*memoryData)(unsigned) = nullptr;
    size_t (*memorySize)(unsigned) = nullptr;
    SerializeSize serializeSize = nullptr;
    Serialize serialize = nullptr;
    Unserialize unserialize = nullptr;
    ApiVersion apiVersion = nullptr;
    decltype(&doCrc32) checksum = nullptr;
    decltype(&GBOverrideFind) findGbOverride = nullptr;
    decltype(&GBIsROM) isGbRom = nullptr;
    decltype(&GBAIsROM) isGbaRom = nullptr;
    decltype(&VFileFromConstMemory) readOnlyRom = nullptr;
};

CoreApi core;
std::mutex coreMutex;
std::mutex windowMutex;
std::mutex audioMutex;
ANativeWindow* window = nullptr;
std::atomic<uint32_t> heldButtons{0};
enum class Cartridge : jint { Unknown=0, Gba=1, Gb=2, Gbc=3 };
Cartridge loadedCartridge = Cartridge::Unknown; // protected by coreMutex
Cartridge windowCartridge = Cartridge::Unknown; // protected by windowMutex
bool geometryReady = false;                       // protected by windowMutex
unsigned frameWidth(Cartridge c) { return c == Cartridge::Gba ? 240 : 160; }
unsigned frameHeight(Cartridge c) { return c == Cartridge::Gba ? 160 : 144; }
bool gameLoaded = false;
bool loadedWithoutBattery = false;                 // protected by coreMutex
bool hasRunFrame = false;
double targetFps = 59.7275;
double sampleRate = 32768.0;
std::atomic<uint64_t> receivedVideo{0};
std::atomic<uint64_t> submittedVideo{0};
std::atomic<uint64_t> failedLocks{0};
std::atomic<uint64_t> rejectedBuffers{0};
std::atomic<int32_t> lastBufferFormat{0};
std::atomic<int32_t> lastWindowError{0};
std::atomic<int32_t> lastBufferWidth{0};
std::atomic<int32_t> lastBufferHeight{0};
std::atomic<uint32_t> lastNonBlackPixels{0};

// Single-producer (core callback), single-consumer (AudioTrack thread), guarded ring.
constexpr size_t AUDIO_CAPACITY = 131072;
std::array<int16_t, AUDIO_CAPACITY> audioRing{};
size_t audioHead = 0, audioTail = 0, audioCount = 0;

void clearAudio() {
    std::lock_guard<std::mutex> lock(audioMutex);
    audioHead = audioTail = audioCount = 0;
}

void pushAudio(const int16_t* samples, size_t n) {
    std::lock_guard<std::mutex> lock(audioMutex);
    for (size_t i = 0; i < n; ++i) {
        if (audioCount == AUDIO_CAPACITY) {
            audioHead = (audioHead + 1) % AUDIO_CAPACITY;
            --audioCount;
        }
        audioRing[audioTail] = samples[i];
        audioTail = (audioTail + 1) % AUDIO_CAPACITY;
        ++audioCount;
    }
}

bool environment(unsigned command, void* data) {
    constexpr unsigned SET_PIXEL_FORMAT = 10;
    constexpr unsigned GET_CAN_DUPE = 3;
    constexpr int RGB565 = 2;
    if (command == SET_PIXEL_FORMAT && data) return *static_cast<int*>(data) == RGB565;
    if (command == GET_CAN_DUPE && data) {
        *static_cast<bool*>(data) = false;
        return true;
    }
    return false; // Unsupported optional frontend extension, not silently emulated.
}

void configureWindow() { // windowMutex held; no surface is a legitimate paused/background state.
    geometryReady = false;
    if (!window || windowCartridge == Cartridge::Unknown) return;
    const auto result = ANativeWindow_setBuffersGeometry(window, frameWidth(windowCartridge),
            frameHeight(windowCartridge), WINDOW_FORMAT_RGBA_8888);
    lastWindowError.store(result);
    geometryReady = result == 0;
    if (result) __android_log_print(ANDROID_LOG_ERROR, "Plump", "Game surface setup failed: %d", result);
}

void video(const void* pixels, unsigned w, unsigned h, size_t pitch) {
    const uint64_t frame = ++receivedVideo;
    std::lock_guard<std::mutex> lock(windowMutex);
    if (!pixels || windowCartridge == Cartridge::Unknown ||
        w != frameWidth(windowCartridge) || h != frameHeight(windowCartridge) ||
        pitch < w * 2 || pitch > 256 * sizeof(uint16_t) || (pitch % sizeof(uint16_t)) != 0) {
        ++rejectedBuffers;
        return;
    }
    if (frame % 180 == 0) {
        // Read the real upstream pixels independently of the window path.
        // A nonzero count separates a black core output from failed posting.
        uint32_t nonBlack = 0;
        const auto* bytes = static_cast<const uint8_t*>(pixels);
        for (unsigned y = 0; y < h; ++y) {
            const auto* row = bytes + static_cast<size_t>(y) * pitch;
            for (unsigned x = 0; x < w; ++x)
                nonBlack += (row[x * 2] | row[x * 2 + 1]) != 0;
        }
        lastNonBlackPixels.store(nonBlack);
    }
    if (!window || !geometryReady) {
        ++rejectedBuffers;
        return;
    }
    ANativeWindow_Buffer buffer{};
    int32_t lockResult = ANativeWindow_lock(window, &buffer, nullptr);
    if (lockResult != 0) {
        lastWindowError.store(lockResult);
        ++failedLocks;
        return;
    }
    lastBufferFormat.store(buffer.format);
    lastBufferWidth.store(buffer.width);
    lastBufferHeight.store(buffer.height);
    bool populated = false;
    if (buffer.format == WINDOW_FORMAT_RGBA_8888 && buffer.width == static_cast<int>(w) &&
        buffer.height == static_cast<int>(h) && buffer.stride >= buffer.width &&
        static_cast<size_t>(buffer.stride) <= std::numeric_limits<size_t>::max() / (4 * h) && buffer.bits) {
        blitRgb565ToRgba8888(pixels, pitch, static_cast<uint8_t*>(buffer.bits),
                            static_cast<size_t>(buffer.stride), w, h);
        populated = true;
    } else {
        ++rejectedBuffers;
    }
    const int32_t postResult = ANativeWindow_unlockAndPost(window);
    if (postResult == 0 && populated) ++submittedVideo;
    else if (postResult != 0) {
        ++failedLocks;
        lastWindowError.store(postResult);
    }
}

void audioSample(int16_t left, int16_t right) {
    const int16_t pair[] = {left, right};
    pushAudio(pair, 2);
}
size_t audioBatch(const int16_t* data, size_t frames) {
    if (data && frames) pushAudio(data, frames * 2);
    return frames;
}
void poll() {}
int16_t input(unsigned port, unsigned device, unsigned /*index*/, unsigned id) {
    if (port || device != 1 || id >= 32) return 0;
    return static_cast<int16_t>((heldButtons.load(std::memory_order_relaxed) >> id) & 1);
}

template <typename T>
bool resolve(T& target, const char* name) {
    target = reinterpret_cast<T>(dlsym(core.handle, name));
    return target != nullptr;
}

constexpr jsize MIN_ROM_BYTES = 192;
constexpr jsize MAX_ROM_BYTES = 32 * 1024 * 1024;

bool validRomSize(jsize count) {
    return count >= MIN_ROM_BYTES && count <= MAX_ROM_BYTES;
}

// Pinned mGBA d58ea8a GBMBCInit and _detectUnlMBC (src/gb/mbc.c)
// can select a different mapper than the first cartridge header. Limit raw
// admission to one explicit non-RTC MBC5 battery class and reject competing
// detectors conservatively, even if a particular ROM would be recognized.
static bool isRawMbc5Battery(const uint8_t* bytes, size_t size) {
    if (size != 1024 * 1024 || bytes[0x143] != 0x80 ||
        bytes[0x147] != 0x1b || bytes[0x148] != 5 || bytes[0x149] != 3 ||
        std::memcmp(bytes + 0x104, "\xce\xed\x66\x66", 4) ||
        !std::memcmp(bytes + size - 4, "GBX!", 4)) return false;
    const auto* footer = bytes + size - 0x7f00;
    if (footer[0x47] >= 0x0b && footer[0x47] <= 0x0d &&
        core.checksum(footer + 4, 0x30) == 0x46195417u) return false;
    switch (core.checksum(bytes + 0x184, 0x30)) {
    case 0x4fdab691u: case 0xc7d8c1dfu: case 0x6d1ea662u:
    case 0x79f34594u: case 0x7e8c539bu: case 0x20d092e2u:
    case 0xd2b57657u: case 0x6c1dcf2du: case 0x99e3449du:
        return false;
    default:
        break;
    }
    if ((bytes[0x104] == 0xce && bytes[0x144] == 0xed && bytes[0x114] == 0x66) ||
        (bytes[0x184] == 0xce && bytes[0x1c4] == 0xed && bytes[0x194] == 0x66))
        return false;
    return true;
}

// The two GBX layouts and the bounded raw MBC5 class have distinct save
// contracts. Mappers with clocks must not silently borrow an SRAM-only contract.
static int expectedGbSaveBytes(const uint8_t* bytes, size_t size) {
    if (size == 1024 * 1024 && std::memcmp(bytes + size - 4, "GBX!", 4)) {
        if (!isRawMbc5Battery(bytes, size)) return -1;
        uint8_t headerCheck = 0;
        for (size_t i = 0x134; i <= 0x14c; ++i)
            headerCheck = static_cast<uint8_t>(headerCheck - bytes[i] - 1);
        if (headerCheck != bytes[0x14d]) return -1;
        GBCartridgeOverride override{};
        override.headerCrc32 = static_cast<int>(core.checksum(bytes + 0x100, 0x50));
        if (core.findGbOverride(nullptr, &override) &&
            (override.mbc != GB_MBC_AUTODETECT || override.model != GB_MODEL_AUTODETECT)) return -1;
        return 32 * 1024;
    }
    // Explicit footer still required for the existing GBX routes.
    if (size < 32768 + 64 || std::memcmp(bytes + size - 4, "GBX!", 4)) return -1;
    const bool plain = bytes[0x147] == 0 && bytes[0x149] == 0;
    const bool mbc1 = bytes[0x147] == 3 && bytes[0x149] == 2;
    if (!plain && !mbc1) return -1;
    // MBC1 addresses at most 2 MiB; without a mapper only 32 KiB is bankable.
    if (bytes[0x148] > (mbc1 ? 6 : 0) || (size_t{32768} << bytes[0x148]) != size - 64)
        return -1;
    uint8_t headerCheck = 0;
    for (size_t i = 0x134; i <= 0x14c; ++i)
        headerCheck = static_cast<uint8_t>(headerCheck - bytes[i] - 1);
    if (headerCheck != bytes[0x14d]) return -1;
    const unsigned ram = mbc1 ? 8 * 1024 : 0;
    const auto be32 = [](const uint8_t* p) -> uint32_t {
        return (uint32_t{p[0]} << 24) | (uint32_t{p[1]} << 16) |
               (uint32_t{p[2]} << 8) | p[3];
    };
    const auto* f = bytes + size - 64;
    if (be32(f + 48) != 64 || be32(f + 52) != 1 || be32(f + 56) != 0 ||
        std::memcmp(f, plain ? "ROM\0" : "MBC1", 4) ||
        f[4] != static_cast<unsigned>(mbc1) || f[5] || f[6] || f[7] ||
        be32(f + 8) != size - 64 || be32(f + 12) != ram ||
        !std::all_of(f + 16, f + 48, [](uint8_t byte) { return byte == 0; })) return -1;
    // _GBCoreReset looks up model/controller exceptions against the complete
    // 80-byte cartridge header. Do not assume header fields beat these overrides.
    GBCartridgeOverride override{};
    override.headerCrc32 = static_cast<int>(core.checksum(bytes + 0x100, 0x50));
    if (core.findGbOverride(nullptr, &override) &&
        (override.mbc != GB_MBC_AUTODETECT || override.model != GB_MODEL_AUTODETECT)) return -1;
    return static_cast<int>(ram);
}

// Both upstream matchers are needed: the Libretro load chooses the first match.
// Each recognizer starts at byte zero in its own read-only VFile.
Cartridge classify(const uint8_t* bytes, size_t size) {
    auto probe = [&](auto recognizer, bool& matches) {
        VFile* input = core.readOnlyRom(bytes, size);
        if (!input) return false;
        matches = recognizer(input);
        return input->close(input);
    };
    bool gb = false, gba = false;
    if (!probe(core.isGbRom, gb) || !probe(core.isGbaRom, gba) || gb == gba) return Cartridge::Unknown;
    if (gba) return Cartridge::Gba;
    if (expectedGbSaveBytes(bytes,size) < 0) return Cartridge::Unknown;
    // mGBA GBDetectModel: color-capable cartridges take the CGB path ahead of SGB.
    // A monochrome Super Game Boy configuration (with borders) is outside this handheld route.
    if (bytes[0x143] & 0x80) return Cartridge::Gbc;
    if (bytes[0x146] == 3 && bytes[0x14b] == 0x33) return Cartridge::Unknown;
    return Cartridge::Gb;
}

jstring error(JNIEnv* env, const char* message) {
    return env->NewStringUTF(message);
}

void releaseGame() {
    if (gameLoaded) core.unload();
    gameLoaded = false;
    loadedWithoutBattery = false;
    loadedCartridge = Cartridge::Unknown;
    {
        std::lock_guard<std::mutex> lock(windowMutex);
        windowCartridge = Cartridge::Unknown;
        geometryReady = false;
    }
    hasRunFrame = false;
    heldButtons.store(0);
    clearAudio();
    receivedVideo = 0;
    submittedVideo = 0;
    failedLocks = 0;
    rejectedBuffers = 0;
    lastWindowError = 0;
    lastBufferFormat = 0;
    lastBufferWidth = 0;
    lastBufferHeight = 0;
    lastNonBlackPixels = 0;
}
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeCore_initialize(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (core.handle) return nullptr;
    core.handle = dlopen("libmgba_libretro.so", RTLD_NOW | RTLD_LOCAL);
    if (!core.handle) {
        const char* detail = dlerror();
        return error(env, detail ? detail : "mGBA library cannot be loaded");
    }
    bool ok = resolve(core.setEnvironment, "retro_set_environment") &&
              resolve(core.setVideo, "retro_set_video_refresh") &&
              resolve(core.setAudio, "retro_set_audio_sample") &&
              resolve(core.setAudioBatch, "retro_set_audio_sample_batch") &&
              resolve(core.setPoll, "retro_set_input_poll") &&
              resolve(core.setInput, "retro_set_input_state") &&
              resolve(core.init, "retro_init") && resolve(core.deinit, "retro_deinit") &&
              resolve(core.load, "retro_load_game") && resolve(core.unload, "retro_unload_game") &&
              resolve(core.run, "retro_run") && resolve(core.reset, "retro_reset") &&
              resolve(core.avInfo, "retro_get_system_av_info") &&
              resolve(core.memoryData, "retro_get_memory_data") &&
              resolve(core.memorySize, "retro_get_memory_size") &&
              resolve(core.readOnlyRom, "VFileFromConstMemory") &&
              resolve(core.checksum, "doCrc32") && resolve(core.findGbOverride, "GBOverrideFind") &&
              resolve(core.isGbRom, "GBIsROM") && resolve(core.isGbaRom, "GBAIsROM");
    if (!ok) {
        dlclose(core.handle);
        core = {};
        return error(env, "Missing required mGBA Libretro or cartridge recognition API symbol");
    }
    resolve(core.serializeSize, "retro_serialize_size");
    resolve(core.serialize, "retro_serialize");
    resolve(core.unserialize, "retro_unserialize");
    resolve(core.apiVersion, "retro_api_version");
    core.setEnvironment(environment);
    core.setVideo(video);
    core.setAudio(audioSample);
    core.setAudioBatch(audioBatch);
    core.setPoll(poll);
    core.setInput(input);
    core.init();
    return nullptr;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_plump_emulator_NativeCore_classifyRom(JNIEnv* env, jclass, jbyteArray bytes) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!core.handle || !bytes || !validRomSize(env->GetArrayLength(bytes))) return 0;
    auto* data = env->GetByteArrayElements(bytes, nullptr);
    if (!data) return 0;
    const auto kind = classify(reinterpret_cast<const uint8_t*>(data), env->GetArrayLength(bytes));
    env->ReleaseByteArrayElements(bytes, data, JNI_ABORT);
    return static_cast<jint>(kind);
}

static jstring loadCartridge(JNIEnv* env, jbyteArray bytes, jint expected) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!core.handle || !bytes) return error(env, "Core not initialized or ROM missing");
    const jsize count = env->GetArrayLength(bytes);
    if (!validRomSize(count)) return error(env, "Invalid ROM size");
    std::vector<uint8_t> candidate;
    try { candidate.resize(static_cast<size_t>(count)); }
    catch (const std::bad_alloc&) { return error(env, "Not enough memory to read ROM"); }
    env->GetByteArrayRegion(bytes, 0, count, reinterpret_cast<jbyte*>(candidate.data()));
    if (env->ExceptionCheck()) return nullptr;
    const Cartridge kind = classify(candidate.data(), candidate.size());
    if (kind == Cartridge::Unknown || static_cast<jint>(kind) != expected)
        return error(env, "Unrecognized or mismatched cartridge; current game kept");
    const int expectedGbSram = kind == Cartridge::Gba ? -1 :
            expectedGbSaveBytes(candidate.data(), candidate.size());
    releaseGame();
    // The pinned mGBA retro_load_game copies game.data into its own mapping.
    // Retain just the verified save type, not a duplicate ROM for the session.
    const GameInfo game{nullptr, candidate.data(), candidate.size(), nullptr};
    if (!core.load(&game)) return error(env, "mGBA rejected the ROM");
    AvInfo av{};
    core.avInfo(&av);
    if (av.geometry.baseWidth != frameWidth(kind) || av.geometry.baseHeight != frameHeight(kind) ||
        (kind != Cartridge::Gba && (core.memorySize(1) != 0 ||
         core.memorySize(0) != static_cast<size_t>(expectedGbSram)))) {
        core.unload();
        return error(env, "Unsupported cartridge video mode or save hardware");
    }
    loadedCartridge = kind;
    loadedWithoutBattery = expectedGbSram == 0;
    {
        std::lock_guard<std::mutex> windowLock(windowMutex);
        windowCartridge = kind;
        configureWindow();
    }
    targetFps = av.timing.fps > 1 && av.timing.fps < 200 ? av.timing.fps : 59.7275;
    sampleRate = av.timing.sampleRate > 8000 && av.timing.sampleRate < 192000 ? av.timing.sampleRate : 32768.0;
    gameLoaded = true;
    hasRunFrame = false;
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeCore_loadGame(JNIEnv* env, jclass, jbyteArray bytes) {
    return loadCartridge(env, bytes, static_cast<jint>(Cartridge::Gba));
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeCore_loadClassifiedGame(JNIEnv* env, jclass, jbyteArray bytes, jint kind) {
    return loadCartridge(env, bytes, kind);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_plump_emulator_NativeCore_hasNoBattery(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!gameLoaded || !loadedWithoutBattery) return JNI_FALSE;
    return core.memorySize(0) == 0 && core.memorySize(1) == 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeCore_runFrame(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (gameLoaded) { core.run(); hasRunFrame = true; }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_plump_emulator_NativeCore_snapshotSaveRam(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!gameLoaded) return nullptr;
    size_t length = core.memorySize(0);
    void* ptr = core.memoryData(0);
    if (!ptr || length == 0 || length > 1024 * 1024) return nullptr;
    auto result = env->NewByteArray(static_cast<jsize>(length));
    if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(length), static_cast<jbyte*>(ptr));
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_plump_emulator_NativeCore_serializerCapabilities(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    return (core.serializeSize ? 1 : 0) | (core.serialize ? 2 : 0) |
           (core.unserialize ? 4 : 0) | (core.apiVersion ? 8 : 0);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_plump_emulator_NativeCore_serializerApiVersion(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    return core.apiVersion ? static_cast<jint>(core.apiVersion()) : -1;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_dev_plump_emulator_NativeCore_captureCheckpoint(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    constexpr size_t MAX_MACHINE_BYTES = 64 * 1024 * 1024;
    constexpr size_t MAX_NATIVE_BYTES = 1024 * 1024;
    if (!gameLoaded || !core.serializeSize || !core.serialize || !core.unserialize ||
            !core.apiVersion || core.apiVersion() != 1) return nullptr;

    const size_t stateSize = core.serializeSize();
    const size_t nativeSize = core.memorySize(0);
    void* nativeData = core.memoryData(0);
    if (stateSize == 0 || stateSize > MAX_MACHINE_BYTES ||
            nativeSize == 0 || nativeSize > MAX_NATIVE_BYTES || !nativeData) return nullptr;

    try {
        std::vector<uint8_t> state(stateSize);
        std::vector<uint8_t> nativeSave(nativeSize);
        std::memcpy(nativeSave.data(), nativeData, nativeSize);
        if (!core.serialize(state.data(), state.size())) return nullptr;

        size_t afterSize = core.memorySize(0);
        void* afterData = core.memoryData(0);
        if (!afterData || afterSize != nativeSize ||
                std::memcmp(afterData, nativeSave.data(), nativeSize) != 0) {
            if (afterData && afterSize == nativeSize)
                std::memcpy(afterData, nativeSave.data(), nativeSize);
            return nullptr;
        }

        jbyteArray stateArray = env->NewByteArray(static_cast<jsize>(stateSize));
        if (!stateArray) return nullptr;
        env->SetByteArrayRegion(stateArray, 0, static_cast<jsize>(stateSize),
                                reinterpret_cast<const jbyte*>(state.data()));
        if (env->ExceptionCheck()) { env->DeleteLocalRef(stateArray); return nullptr; }
        jbyteArray nativeArray = env->NewByteArray(static_cast<jsize>(nativeSize));
        if (!nativeArray) { env->DeleteLocalRef(stateArray); return nullptr; }
        env->SetByteArrayRegion(nativeArray, 0, static_cast<jsize>(nativeSize),
                                reinterpret_cast<const jbyte*>(nativeSave.data()));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(stateArray);
            env->DeleteLocalRef(nativeArray);
            return nullptr;
        }
        jclass byteArrayClass = env->FindClass("[B");
        if (!byteArrayClass) {
            env->DeleteLocalRef(stateArray);
            env->DeleteLocalRef(nativeArray);
            return nullptr;
        }
        jobjectArray result = env->NewObjectArray(2, byteArrayClass, nullptr);
        env->DeleteLocalRef(byteArrayClass);
        if (result) {
            env->SetObjectArrayElement(result, 0, stateArray);
            env->SetObjectArrayElement(result, 1, nativeArray);
        }
        env->DeleteLocalRef(stateArray);
        env->DeleteLocalRef(nativeArray);
        return env->ExceptionCheck() ? nullptr : result;
    } catch (const std::bad_alloc&) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeCore_restoreCheckpoint(JNIEnv* env, jclass, jbyteArray stateArray,
                                                      jbyteArray nativeArray) {
    std::lock_guard<std::mutex> lock(coreMutex);
    constexpr size_t MAX_MACHINE_BYTES = 64 * 1024 * 1024;
    constexpr size_t MAX_NATIVE_BYTES = 1024 * 1024;
    if (!gameLoaded || !stateArray || !nativeArray || !core.unserialize ||
            !core.serializeSize || !core.apiVersion || core.apiVersion() != 1)
        return error(env, "Pinned mGBA state restore is unavailable");
    const jsize stateLength = env->GetArrayLength(stateArray);
    const jsize nativeLength = env->GetArrayLength(nativeArray);
    const size_t expectedState = core.serializeSize();
    const size_t expectedNative = core.memorySize(0);
    if (stateLength <= 0 || static_cast<size_t>(stateLength) > MAX_MACHINE_BYTES ||
            static_cast<size_t>(stateLength) != expectedState || nativeLength <= 0 ||
            static_cast<size_t>(nativeLength) > MAX_NATIVE_BYTES ||
            static_cast<size_t>(nativeLength) != expectedNative || !core.memoryData(0))
        return error(env, "Pinned mGBA checkpoint lengths do not match the loaded core");
    try {
        std::vector<uint8_t> state(static_cast<size_t>(stateLength));
        std::vector<uint8_t> nativeSave(static_cast<size_t>(nativeLength));
        env->GetByteArrayRegion(stateArray, 0, stateLength, reinterpret_cast<jbyte*>(state.data()));
        if (env->ExceptionCheck()) return error(env, "Cannot read checkpoint machine state");
        env->GetByteArrayRegion(nativeArray, 0, nativeLength, reinterpret_cast<jbyte*>(nativeSave.data()));
        if (env->ExceptionCheck()) return error(env, "Cannot read checkpoint native save");
        if (!core.unserialize(state.data(), state.size()))
            return error(env, "Pinned mGBA rejected checkpoint machine state");

        // State loading can rewind the core's SRAM. Reacquire its current pointer and
        // bind the verified native half of the pair after unserialize.
        size_t afterSize = core.memorySize(0);
        void* afterData = core.memoryData(0);
        if (!afterData || afterSize != nativeSave.size())
            return error(env, "mGBA native save region changed after state restore");
        std::memcpy(afterData, nativeSave.data(), nativeSave.size());
        afterSize = core.memorySize(0);
        afterData = core.memoryData(0);
        if (!afterData || afterSize != nativeSave.size() ||
                std::memcmp(afterData, nativeSave.data(), nativeSave.size()) != 0)
            return error(env, "mGBA native save readback mismatch after state restore");
        hasRunFrame = true;
        return nullptr;
    } catch (const std::bad_alloc&) {
        return error(env, "Not enough memory for bounded mGBA state restore");
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_plump_emulator_NativeCore_saveRamSize(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!gameLoaded) return 0;
    size_t length = core.memorySize(0);
    void* ptr = core.memoryData(0);
    if (!ptr || length == 0 || length > 1024 * 1024) return 0;
    return static_cast<jint>(length);
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeCore_restoreSaveRamChecked(JNIEnv* env, jclass, jbyteArray data) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!gameLoaded || !data) return error(env, "No loaded core or save");
    const jsize size = env->GetArrayLength(data);
    const size_t capacity = core.memorySize(0);
    void* ptr = core.memoryData(0);
    // Only pinned mGBA's verified pre-first-frame SRAM autodetection case:
    // 32 KiB PLSV v1 SRAM into its still-undetected 128 KiB save buffer.
    // The game then identifies SRAM32K when it starts. Reject all other
    // length mismatches, especially after the emulator has run any frames.
    const bool legacySram = loadedCartridge == Cartridge::Gba && !hasRunFrame && size == 32 * 1024 && capacity == 128 * 1024;
    if (!ptr || capacity == 0 || capacity > 1024 * 1024 || size <= 0 ||
            (static_cast<size_t>(size) != capacity && !legacySram))
        return error(env, "Native save size does not match the loaded core");
    if (legacySram)
        std::memset(static_cast<uint8_t*>(ptr) + size, 0xFF, capacity - size);
    env->GetByteArrayRegion(data, 0, size, static_cast<jbyte*>(ptr));
    if (env->ExceptionCheck()) return error(env, "Unable to copy save RAM");
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeCore_setButtons(JNIEnv*, jclass, jint mask) {
    heldButtons.store(static_cast<uint32_t>(mask), std::memory_order_release);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeCore_setSurface(JNIEnv* env, jclass, jobject surface) {
    std::lock_guard<std::mutex> lock(windowMutex);
    if (window) { ANativeWindow_release(window); window = nullptr; }
    if (surface) window = ANativeWindow_fromSurface(env, surface);
    configureWindow();
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeCore_videoDiagnostics(JNIEnv* env, jclass) {
    std::string report = "frames=" + std::to_string(receivedVideo.load()) +
        " posted=" + std::to_string(submittedVideo.load()) +
        " nonBlack=" + std::to_string(lastNonBlackPixels.load()) +
        " lockFail=" + std::to_string(failedLocks.load()) +
        " reject=" + std::to_string(rejectedBuffers.load()) +
        " fmt=" + std::to_string(lastBufferFormat.load()) +
        " size=" + std::to_string(lastBufferWidth.load()) + "x" +
        std::to_string(lastBufferHeight.load()) +
        " err=" + std::to_string(lastWindowError.load());
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_plump_emulator_NativeCore_drainAudio(JNIEnv* env, jclass, jshortArray samples) {
    return plump::drainPcm(env, samples, audioMutex, audioRing, audioHead, audioCount);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeCore_discardAudio(JNIEnv*, jclass) {
    clearAudio(); // Prevent stale audio from replaying after pause/background.
}

extern "C" JNIEXPORT jdouble JNICALL
Java_dev_plump_emulator_NativeCore_frameRate(JNIEnv*, jclass) { return targetFps; }
extern "C" JNIEXPORT jint JNICALL
Java_dev_plump_emulator_NativeCore_audioRate(JNIEnv*, jclass) { return static_cast<jint>(sampleRate); }

extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeCore_unloadGame(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (core.handle) releaseGame();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeCore_shutdown(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (core.handle) {
        releaseGame();
        core.deinit();
        dlclose(core.handle);
        core = {};
    }
    std::lock_guard<std::mutex> surfaceLock(windowMutex);
    if (window) { ANativeWindow_release(window); window = nullptr; }
}
