#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include "nds_pixels.hpp"
#include "nds_cartridge_family.hpp"

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <new>
#include <chrono>
#include <memory>
#include <string>
#include <utility>
#include <vector>

// Narrow Libretro ABI adapter for pinned melonDS DS; no emulation code.
namespace {
struct GameInfo { const char* path; const void* data; size_t size; const char* meta; };
struct Geometry { unsigned baseWidth, baseHeight, maxWidth, maxHeight; float aspect; };
struct Timing { double fps, sampleRate; };
struct AvInfo { Geometry geometry; Timing timing; };
struct Variable { const char* key; const char* value; };
using Environment = bool (*)(unsigned, void*);
using Video = void (*)(const void*, unsigned, unsigned, size_t);
using Audio = void (*)(int16_t, int16_t);
using AudioBatch = size_t (*)(const int16_t*, size_t);
using Poll = void (*)();
using Input = int16_t (*)(unsigned, unsigned, unsigned, unsigned);
using SerializeSize = size_t (*)();
using Serialize = bool (*)(void*, size_t);
using Unserialize = bool (*)(const void*, size_t);
using ApiVersion = unsigned (*)();
#ifdef PLUMP_E3_DLDI_TEST
// Mirrors the fixed-width, pinned E2 libretro test-export ABI exactly.
struct DldiStatusV1 {
    uint32_t version, state, firstError, lastError, lastFatResult;
    uint64_t imageBytes, sectorsRead, sectorsWritten, readFailures, writeFailures;
    uint64_t dldiReadCalls, dldiWriteCalls, dldiReadFailures, dldiWriteFailures;
    uint32_t readOnly, folderSync, dirty, flushAttempted, flushSucceeded;
    uint32_t closeAttempted, closeSucceeded;
};
static_assert(sizeof(DldiStatusV1) == 128, "Pinned E2 DLDI ABI size changed");
#endif

struct Api {
    void* handle = nullptr;
    void (*setEnvironment)(Environment) = nullptr;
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
    void (*avInfo)(AvInfo*) = nullptr;
    void* (*memoryData)(unsigned) = nullptr;
    size_t (*memorySize)(unsigned) = nullptr;
    SerializeSize serializeSize = nullptr;
    Serialize serialize = nullptr;
    Unserialize unserialize = nullptr;
    ApiVersion apiVersion = nullptr;
#ifdef PLUMP_E3_DLDI_TEST
    bool (*dldiStatus)(DldiStatusV1*) = nullptr;
    bool (*dldiClose)() = nullptr;
#endif
};

Api api;
std::mutex coreMutex, surfaceMutex, audioMutex;
ANativeWindow* topWindow = nullptr;
ANativeWindow* lowerWindow = nullptr;
std::string systemDir, saveDir;
std::vector<uint8_t> rom;
bool loaded = false;
#ifdef PLUMP_E4M_RUNTIME
// Single owned scratch allocation, protected by coreMutex, released on unload.
// No state bytes escape except through freshly owned Java arrays.
std::unique_ptr<uint8_t[]> checkpointScratch;
size_t checkpointScratchSize=0;
#endif
#ifdef PLUMP_E3_DLDI_TEST
bool experimentalDldi = false; // Written only while holding coreMutex.
#endif
// This pinned melonDS revision retains renderer configuration after unloading
// its Console. Loading another ROM into that core dereferences the null Console
// in UpdateRenderer. A load attempt (even a rejected one) requires a fresh
// retro_deinit -> callback registration -> retro_init before the next load.
bool needsCoreReset = false;
std::atomic<uint32_t> buttonMask{0};
#ifdef PLUMP_E4M_RUNTIME
uint32_t latchedFrameMask=0; // only under coreMutex during one retro_run
#endif
std::atomic<uint64_t> touchState{0};
std::atomic<uint64_t> videoFrames{0}, postedFrames{0}, rejectedFrames{0};
double fps = 59.8261, audioRate = 32768;

constexpr size_t AUDIO_CAPACITY = 131072;
std::array<int16_t, AUDIO_CAPACITY> audioBuffer{};
size_t audioRead = 0, audioWrite = 0, audioCount = 0;

void emptyAudio() {
    std::lock_guard<std::mutex> lock(audioMutex);
    audioRead = audioWrite = audioCount = 0;
}
void appendAudio(const int16_t* samples, size_t count) {
    if (!samples) return;
    std::lock_guard<std::mutex> lock(audioMutex);
    for (size_t i = 0; i < count; ++i) {
        if (audioCount == AUDIO_CAPACITY) {
            audioRead = (audioRead + 1) % AUDIO_CAPACITY;
            --audioCount;
        }
        audioBuffer[audioWrite] = samples[i];
        audioWrite = (audioWrite + 1) % AUDIO_CAPACITY;
        ++audioCount;
    }
}

// All runtime core options are controlled here, never by an online provider.
// Upstream's networking code is compiled for build compatibility, but DS
// networking is explicitly disabled and the APK has no INTERNET permission.
bool environment(unsigned command, void* data) {
    if (!data) return false;
    switch (command) {
        case 3:  // GET_CAN_DUPE
            *static_cast<bool*>(data) = false;
            return true;
        case 9:  // GET_SYSTEM_DIRECTORY
        case 30: // GET_CORE_ASSETS_DIRECTORY
            *static_cast<const char**>(data) = systemDir.c_str();
            return true;
        case 10: // SET_PIXEL_FORMAT: XRGB8888 is 1
            return *static_cast<int*>(data) == 1;
        case 15: { // GET_VARIABLE
            auto* option = static_cast<Variable*>(data);
            if (!option->key) return false;
            struct Entry { const char* name; const char* value; };
            static constexpr Entry forced[] = {
                {"melonds_network_mode", "disabled"},
                {"melonds_homebrew_sdcard", "disabled"},
                {"melonds_homebrew_sync_sdcard_to_host", "disabled"},
                {"melonds_dsi_sdcard", "disabled"},
                {"melonds_dsi_sdcard_sync_sdcard_to_host", "disabled"},
                {"melonds_console_mode", "ds"},
                {"melonds_boot_mode", "direct"},
                {"melonds_sysfile_mode", "builtin"},
                {"melonds_screen_layout1", "top-bottom"},
                {"melonds_number_of_screen_layouts", "1"},
                {"melonds_screen_gap", "0"},
                {"melonds_touch_mode", "pointer"},
                {"melonds_render_mode", "software"},
                {"melonds_show_cursor", "disabled"},
            };
            for (const auto& pair : forced) {
                if (std::strcmp(option->key, pair.name) == 0) {
#ifdef PLUMP_E3_DLDI_TEST
                    // The ordinary production flavor never compiles this.
                    // E3 test sessions select the isolated working image only.
                    if (experimentalDldi &&
                            std::strcmp(pair.name, "melonds_homebrew_sdcard") == 0) {
                        option->value = "enabled";
                        return true;
                    }
#endif
                    option->value = pair.value;
                    return true;
                }
            }
            option->value = nullptr;
            return false;
        }
        case 17: // GET_VARIABLE_UPDATE
            *static_cast<bool*>(data) = false;
            return true;
        case 31: // GET_SAVE_DIRECTORY
            *static_cast<const char**>(data) = saveDir.c_str();
            return true;
        case 52: // GET_CORE_OPTIONS_VERSION; core options v2 are supported
            *static_cast<unsigned*>(data) = 2;
            return true;
        case 67: // SET_CORE_OPTIONS_V2: definitions are registered by the core
        case 16: // SET_VARIABLES: legacy fallback
        case 11: // SET_INPUT_DESCRIPTORS
            return true;
        default:
            return false;
    }
}

void video(const void* pixels, unsigned width, unsigned height, size_t pitch) {
    ++videoFrames;
    if (!pixels || width != 256 || height != 384 || pitch < 1024) {
        ++rejectedFrames;
        return;
    }
    std::lock_guard<std::mutex> lock(surfaceMutex);
    if (!topWindow || !lowerWindow) { ++rejectedFrames; return; }
    ANativeWindow_Buffer top{}, lower{};
    if (ANativeWindow_lock(topWindow, &top, nullptr) != 0) { ++rejectedFrames; return; }
    if (ANativeWindow_lock(lowerWindow, &lower, nullptr) != 0) {
        ANativeWindow_unlockAndPost(topWindow);
        ++rejectedFrames;
        return;
    }
    const bool okay = top.format == WINDOW_FORMAT_RGBA_8888 &&
        lower.format == WINDOW_FORMAT_RGBA_8888 && top.width >= 256 && top.height >= 192 &&
        lower.width >= 256 && lower.height >= 192 && top.bits && lower.bits &&
        splitNdsFrame(pixels, width, height, pitch, static_cast<uint8_t*>(top.bits),
                      top.stride, static_cast<uint8_t*>(lower.bits), lower.stride);
    const int topResult = ANativeWindow_unlockAndPost(topWindow);
    const int lowerResult = ANativeWindow_unlockAndPost(lowerWindow);
    if (okay && topResult == 0 && lowerResult == 0) ++postedFrames;
    else ++rejectedFrames;
}
void audioSample(int16_t left, int16_t right) {
    const int16_t pair[] = {left, right};
    appendAudio(pair, 2);
}
size_t audioBatch(const int16_t* data, size_t count) {
    appendAudio(data, count * 2);
    return count;
}
void inputPoll() {}
int16_t input(unsigned port, unsigned device, unsigned index, unsigned id) {
    if (port != 0 || index != 0) return 0;
    if (device == 1) {
        if (id >= 32) return 0;
        auto mask=buttonMask.load(std::memory_order_relaxed);
#ifdef PLUMP_E4M_RUNTIME
        mask|=latchedFrameMask;
#endif
        return (mask >> id) & 1;
    }
    if (device == 6) {
        const uint64_t touch = touchState.load(std::memory_order_relaxed);
        if (id == 0) return static_cast<int16_t>((touch >> 1) & 0xFFFF);
        if (id == 1) return static_cast<int16_t>((touch >> 17) & 0xFFFF);
        if (id == 2) return static_cast<int16_t>(touch & 1);
    }
    return 0;
}

void registerCallbacks() {
    api.setEnvironment(environment);
    api.setVideo(video);
    api.setAudio(audioSample);
    api.setAudioBatch(audioBatch);
    api.setPoll(inputPoll);
    api.setInput(input);
}

// Called only under coreMutex with no running emulator/audio workers. Keep the
// core loaded in the same dynamic library; retro_deinit reconstructs the
// internal state, and the pinned core discards callbacks during deinit.
void resetBeforeNextLoad() {
    if (!needsCoreReset) return;
    api.deinit();
    registerCallbacks();
    api.init();
    needsCoreReset = false;
}

template <typename Function>
bool symbol(Function& output, const char* name) {
    output = reinterpret_cast<Function>(dlsym(api.handle, name));
    return output != nullptr;
}
[[maybe_unused]] jstring problem(JNIEnv* env, const std::string& message) { return env->ExceptionCheck()?nullptr:env->NewStringUTF(message.c_str()); }
jstring problem(JNIEnv* env,const char* message) { return env->ExceptionCheck()?nullptr:env->NewStringUTF(message); }
void unload() {
    if (loaded) api.unload();
    loaded = false;
#ifdef PLUMP_E4M_RUNTIME
    checkpointScratch.reset();
    checkpointScratchSize=0;
#endif
    rom.clear();
    buttonMask = 0;
#ifdef PLUMP_E4M_RUNTIME
    latchedFrameMask=0;
#endif
    touchState = 0;
    emptyAudio();
    videoFrames = postedFrames = rejectedFrames = 0;
}
void replaceWindow(JNIEnv* env, jobject surface, ANativeWindow*& target) {
    std::lock_guard<std::mutex> lock(surfaceMutex);
    if (target) { ANativeWindow_release(target); target = nullptr; }
    if (surface) {
        target = ANativeWindow_fromSurface(env, surface);
        if (target) {
            int result = ANativeWindow_setBuffersGeometry(target, 256, 192, WINDOW_FORMAT_RGBA_8888);
            if (result != 0) __android_log_print(ANDROID_LOG_ERROR, "PlumpDS",
                                                   "DS surface setup failed: %d", result);
        }
    }
}
} // namespace

jstring initializeCore(JNIEnv* env, jstring system, jstring save, bool experimental) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (api.handle) return problem(env, "DS core is already initialized");
#ifndef PLUMP_E3_DLDI_TEST
    if (experimental) return problem(env, "Experimental virtual SD is not compiled in this variant");
#else
    experimentalDldi = false;
#endif
    if (!system || !save) return problem(env, "Private DS storage unavailable");
    const char* sys = env->GetStringUTFChars(system, nullptr);
    if (!sys) return nullptr; // JNI has a pending allocation exception.
    const char* sav = env->GetStringUTFChars(save, nullptr);
    if (!sav) {
        env->ReleaseStringUTFChars(system, sys);
        return nullptr;
    }
    systemDir.assign(sys);
    saveDir.assign(sav);
    env->ReleaseStringUTFChars(system, sys);
    env->ReleaseStringUTFChars(save, sav);
    api.handle = dlopen("libmelondsds_libretro.so", RTLD_NOW | RTLD_LOCAL);
    if (!api.handle) {
        const char* reason = dlerror();
        return problem(env, reason ? reason : "melonDS DS core unavailable");
    }
    const bool okay = symbol(api.setEnvironment, "retro_set_environment") &&
        symbol(api.setVideo, "retro_set_video_refresh") &&
        symbol(api.setAudio, "retro_set_audio_sample") &&
        symbol(api.setAudioBatch, "retro_set_audio_sample_batch") &&
        symbol(api.setPoll, "retro_set_input_poll") &&
        symbol(api.setInput, "retro_set_input_state") &&
        symbol(api.init, "retro_init") && symbol(api.deinit, "retro_deinit") &&
        symbol(api.load, "retro_load_game") && symbol(api.unload, "retro_unload_game") &&
        symbol(api.run, "retro_run") && symbol(api.avInfo, "retro_get_system_av_info") &&
        symbol(api.memoryData, "retro_get_memory_data") &&
        symbol(api.memorySize, "retro_get_memory_size");
    if (!okay) { dlclose(api.handle); api = {}; return problem(env, "Missing melonDS Libretro symbol"); }
    symbol(api.serializeSize, "retro_serialize_size");
    symbol(api.serialize, "retro_serialize");
    symbol(api.unserialize, "retro_unserialize");
    symbol(api.apiVersion, "retro_api_version");
#ifdef PLUMP_E3_DLDI_TEST
    if (experimental &&
            (!symbol(api.dldiStatus, "melondsds_dldi_status_v1") ||
             !symbol(api.dldiClose, "melondsds_dldi_close_v1"))) {
        dlclose(api.handle);
        api = {};
        return problem(env, "Experimental melonDS lacks the exact E2 health/close ABI");
    }
    experimentalDldi = experimental;
#endif
    registerCallbacks();
    api.init();
    needsCoreReset = false;
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeDs_initialize(JNIEnv* env, jclass, jstring system, jstring save) {
    return initializeCore(env, system, save, false);
}

#ifdef PLUMP_E3_DLDI_TEST
namespace {
jlongArray encodeE3DldiStatus(JNIEnv* env, const DldiStatusV1& after, bool closeReturned) {
    const jlong result[] = {
        after.version, after.state, after.firstError, after.lastError,
        after.lastFatResult, static_cast<jlong>(after.imageBytes),
        static_cast<jlong>(after.sectorsRead), static_cast<jlong>(after.sectorsWritten),
        static_cast<jlong>(after.readFailures), static_cast<jlong>(after.writeFailures),
        static_cast<jlong>(after.dldiReadCalls), static_cast<jlong>(after.dldiWriteCalls),
        static_cast<jlong>(after.dldiReadFailures), static_cast<jlong>(after.dldiWriteFailures),
        after.readOnly, after.folderSync, after.dirty, after.flushAttempted,
        after.flushSucceeded, after.closeAttempted, after.closeSucceeded,
        closeReturned ? 1LL : 0LL
    };
    jlongArray array = env->NewLongArray(static_cast<jsize>(sizeof(result) / sizeof(result[0])));
    if (array) env->SetLongArrayRegion(array, 0,
            static_cast<jsize>(sizeof(result) / sizeof(result[0])), result);
    return array;
}
} // namespace

// Never exported from the production host. The literal package guard is a
// second layer beyond the Java BuildConfig and Android app sandbox.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_plump_emulator_NativeDs_configureE3NativeFault(
        JNIEnv* env, jclass, jstring packageName, jstring modeName) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!packageName || !modeName || loaded || api.handle) return JNI_FALSE;
    const char* package = env->GetStringUTFChars(packageName, nullptr);
    if (!package) return JNI_FALSE;
    const bool isTestPackage = std::strcmp(package, "dev.plump.emulator.e3native") == 0 ||
            std::strcmp(package, "dev.plump.emulator.e3close") == 0;
    env->ReleaseStringUTFChars(packageName, package);
    if (!isTestPackage) return JNI_FALSE;
    const char* rawMode = env->GetStringUTFChars(modeName, nullptr);
    if (!rawMode) return JNI_FALSE;
    const std::string mode(rawMode);
    env->ReleaseStringUTFChars(modeName, rawMode);
    if (mode != "NONE" && mode != "DLDI_WRITE" &&
            mode != "STREAM_FLUSH" && mode != "FILE_CLOSE") return JNI_FALSE;
    const char* const names[] = {
        "PLUMP_E2_FAIL_NEXT_DLDI_WRITE", "PLUMP_E2_FAIL_STREAM_FLUSH",
        "PLUMP_E2_FAIL_FILE_CLOSE"
    };
    const bool select[] = {mode == "DLDI_WRITE", mode == "STREAM_FLUSH", mode == "FILE_CLOSE"};
    for (size_t index = 0; index < 3; ++index) {
        if ((select[index] ? setenv(names[index], "1", 1) : unsetenv(names[index])) != 0)
            return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_plump_emulator_NativeDs_snapshotE3DldiStatus(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!experimentalDldi || !loaded || !api.dldiStatus) return nullptr;
    DldiStatusV1 status{};
    if (!api.dldiStatus(&status) || status.version != 1 ||
            status.imageBytes != 128ULL * 1024 * 1024) return nullptr;
    return encodeE3DldiStatus(env, status, false);
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeDs_initializeE3(JNIEnv* env, jclass, jstring system, jstring save) {
    return initializeCore(env, system, save, true);
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_plump_emulator_NativeDs_closeE3Dldi(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!experimentalDldi || !loaded || !api.dldiStatus || !api.dldiClose)
        return nullptr;
    // The caller MUST have already stopped emulator and audio loops under the
    // EmulatorSessionOwner transition lock. A new frame cannot run concurrently
    // with this close because both paths hold coreMutex.
    DldiStatusV1 before{};
    if (!api.dldiStatus(&before) || before.version != 1 || before.state != 2 ||
            before.imageBytes != 128ULL * 1024 * 1024)
        return nullptr;
    const bool closeReturned = api.dldiClose();
    DldiStatusV1 after{};
    if (!api.dldiStatus(&after)) return nullptr;
    return encodeE3DldiStatus(env, after, closeReturned);
}
#endif

static jstring loadCoreLocked(JNIEnv* env, jbyteArray bytes) {
    if (!api.handle) return problem(env, "DS core unavailable");
    using namespace plump::nds;
    if (!bytes) return problem(env, refusal(CartridgeFamily::INVALID_SIZE));
    const jsize size = env->GetArrayLength(bytes);
    if (size < static_cast<jsize>(minRomBytes) || size > static_cast<jsize>(maxRomBytes))
        return problem(env, refusal(CartridgeFamily::INVALID_SIZE));
    std::vector<uint8_t> candidate;
    try { candidate.resize(static_cast<size_t>(size)); }
    catch (const std::bad_alloc&) { return problem(env, "Insufficient native memory for ROM input"); }
    env->GetByteArrayRegion(bytes, 0, size, reinterpret_cast<jbyte*>(candidate.data()));
    if (env->ExceptionCheck()) return nullptr;
    // Inspect the same owned bytes that will reach retro_load_game. A refused
    // family never unloads the current game or reinitializes its native host.
    if (const char* reason = refusal(inspect(candidate.data(), candidate.size())))
        return problem(env, reason);
    unload();
    rom = std::move(candidate);
    resetBeforeNextLoad();
    const GameInfo content{"plump-local.nds", rom.data(), rom.size(), nullptr};
    needsCoreReset = true; // A failed load may also leave partial core state.
    const bool accepted=api.load(&content);
#ifdef PLUMP_E4M_RUNTIME
    // Exact accepted frontend GameInfo owns its own deep copy. Retaining
    // the host input allocation after retro_load_game is redundant.
    std::vector<uint8_t>().swap(rom);
#endif
    if (!accepted) {
        api.unload(); // Clean up any partially loaded core tasks/console.
        unload();
        return problem(env, "melonDS rejected DS ROM");
    }
    loaded = true;
    AvInfo av{};
    api.avInfo(&av);
    fps = av.timing.fps > 1 && av.timing.fps < 200 ? av.timing.fps : 59.8261;
    audioRate = av.timing.sampleRate >= 8000 && av.timing.sampleRate <= 192000 ? av.timing.sampleRate : 32768;
    __android_log_print(ANDROID_LOG_INFO, "PlumpDS", "DS loaded: geometry %ux%u, fps %.3f",
                        av.geometry.baseWidth, av.geometry.baseHeight, fps);
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeDs_load(JNIEnv* env, jclass, jbyteArray bytes) {
    std::lock_guard<std::mutex> lock(coreMutex);
    return loadCoreLocked(env, bytes);
}

#if defined(PLUMP_E4H_PROVISION) && defined(PLUMP_E3_DLDI_TEST)
// Only the isolated E4H native host exports this operation. With the
// frozen software/direct-boot core, load installs the ROM before retro_run.
// Hold the same mutex as frame() across load, close AND unload: even an
// accidentally queued frame cannot execute a single guest frame here.
extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_plump_emulator_NativeDs_provisionE4h(JNIEnv* env, jclass, jbyteArray bytes) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!experimentalDldi || loaded || !api.handle || !api.dldiStatus || !api.dldiClose)
        return nullptr;
    if (loadCoreLocked(env, bytes) || env->ExceptionCheck() || !loaded) return nullptr;
#ifdef PLUMP_E4M_RUNTIME
    if(api.memorySize(0)!=0) { unload(); return nullptr; }
#endif
    DldiStatusV1 before{}, after{};
    jlongArray result = nullptr;
    if (api.dldiStatus(&before) && before.version == 1 && before.state == 2 &&
            before.imageBytes == 128ULL * 1024 * 1024 &&
            before.dldiReadCalls == 0 && before.dldiWriteCalls == 0 &&
            videoFrames.load() == 0) {
        const bool closed = api.dldiClose();
        if (api.dldiStatus(&after)) result = encodeE3DldiStatus(env, after, closed);
    }
    unload(); // No live game can escape the provisioning operation.
    return result;
}
#endif

extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeDs_frame(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (loaded) api.run();
}
#ifdef PLUMP_E4M_RUNTIME
extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeDs_frameLatched(JNIEnv*,jclass,jint mask) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if(!loaded)return;
    latchedFrameMask=static_cast<uint32_t>(mask);
    api.run();
    latchedFrameMask=0;
}
#endif
extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_plump_emulator_NativeDs_snapshot(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!loaded) return nullptr;
    size_t size = api.memorySize(0);
    void* data = api.memoryData(0);
    if (!data || size == 0 || size > 1024 * 1024) return nullptr;
    jbyteArray result = env->NewByteArray(static_cast<jsize>(size));
    if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(size), static_cast<jbyte*>(data));
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_plump_emulator_NativeDs_serializerCapabilities(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    return (api.serializeSize ? 1 : 0) | (api.serialize ? 2 : 0) |
           (api.unserialize ? 4 : 0) | (api.apiVersion ? 8 : 0);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_plump_emulator_NativeDs_serializerApiVersion(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    return api.apiVersion ? static_cast<jint>(api.apiVersion()) : -1;
}

static jobjectArray captureCheckpointLocked(JNIEnv* env, jlongArray metrics, [[maybe_unused]] bool reuse) {
    using Clock=std::chrono::steady_clock;
    auto tick=[](){return std::chrono::duration_cast<std::chrono::microseconds>(
        Clock::now().time_since_epoch()).count();};
    const auto begin=tick();
    std::lock_guard<std::mutex> lock(coreMutex);
    const auto acquired=tick();
    constexpr size_t MAX_MACHINE_BYTES = 64 * 1024 * 1024;
    constexpr size_t MAX_NATIVE_BYTES = 1024 * 1024;
    if (!loaded || !api.serializeSize || !api.serialize || !api.unserialize ||
            !api.apiVersion || api.apiVersion() != 1) return nullptr;

    const size_t stateSize = api.serializeSize();
    const auto sized=tick();
    const size_t nativeSize = api.memorySize(0);
    void* nativeData = api.memoryData(0);
    if (stateSize == 0 || stateSize > MAX_MACHINE_BYTES ||
            nativeSize == 0 || nativeSize > MAX_NATIVE_BYTES || !nativeData) return nullptr;

    try {
        const auto allocating=tick();
        std::vector<uint8_t> state;
        uint8_t* machine=nullptr;
#ifdef PLUMP_E4M_RUNTIME
        if(reuse) {
            if(checkpointScratchSize!=stateSize) {
                checkpointScratch.reset();
                checkpointScratchSize=0;
                checkpointScratch.reset(new uint8_t[stateSize]);
                checkpointScratchSize=stateSize;
            }
            machine=checkpointScratch.get();
            // Upstream skips reserved header/section bytes. Preserve the
            // previous zero-initialized buffer semantics on every reuse.
            std::memset(machine,0,stateSize);
        } else
#endif
        {
            state.resize(stateSize);
            machine=state.data();
        }
        std::vector<uint8_t> nativeSave(nativeSize);
        const auto allocated=tick();
        std::memcpy(nativeSave.data(), nativeData, nativeSize);
        const auto extracted=tick();
        if (!api.serialize(machine,stateSize)) return nullptr;
        const auto serialized=tick();

        const size_t afterSize = api.memorySize(0);
        void* afterData = api.memoryData(0);
        if (!afterData || afterSize != nativeSize ||
                std::memcmp(afterData, nativeSave.data(), nativeSize) != 0) {
            if (afterData && afterSize == nativeSize)
                std::memcpy(afterData, nativeSave.data(), nativeSize);
            return nullptr;
        }

        const auto checked=tick();
        jbyteArray stateArray = env->NewByteArray(static_cast<jsize>(stateSize));
        if (!stateArray) return nullptr;
        const auto javaAllocated=tick();
        env->SetByteArrayRegion(stateArray, 0, static_cast<jsize>(stateSize),
                                reinterpret_cast<const jbyte*>(machine));
        if (env->ExceptionCheck()) { env->DeleteLocalRef(stateArray); return nullptr; }
        const auto transferred=tick();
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
        if(metrics && env->GetArrayLength(metrics)==10 && !env->ExceptionCheck()) {
            const jlong values[]={acquired-begin,sized-acquired,allocated-allocating,
                extracted-allocated,serialized-extracted,checked-serialized,
                javaAllocated-checked,transferred-javaAllocated,tick()-transferred,
                static_cast<jlong>(stateSize)};
            env->SetLongArrayRegion(metrics,0,10,values);
        }
        return env->ExceptionCheck() ? nullptr : result;
    } catch (const std::bad_alloc&) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_dev_plump_emulator_NativeDs_captureCheckpoint(JNIEnv* env,jclass) {
    return captureCheckpointLocked(env,nullptr,false);
}
#ifdef PLUMP_E4M_RUNTIME
extern "C" JNIEXPORT jobjectArray JNICALL
Java_dev_plump_emulator_NativeDs_captureProfiled(JNIEnv* env,jclass,jlongArray metrics,jboolean reuse) {
    return captureCheckpointLocked(env,metrics,reuse==JNI_TRUE);
}
#endif

extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeDs_restoreCheckpoint(JNIEnv* env, jclass, jbyteArray stateArray,
                                                    jbyteArray nativeArray) {
    std::lock_guard<std::mutex> lock(coreMutex);
    constexpr size_t MAX_MACHINE_BYTES = 64 * 1024 * 1024;
    constexpr size_t MAX_NATIVE_BYTES = 1024 * 1024;
    if (!loaded || !stateArray || !nativeArray || !api.unserialize ||
            !api.serializeSize || !api.apiVersion || api.apiVersion() != 1)
        return problem(env, "Pinned melonDS state restore is unavailable");
    const jsize stateLength = env->GetArrayLength(stateArray);
    const jsize nativeLength = env->GetArrayLength(nativeArray);
    const size_t expectedState = api.serializeSize();
    const size_t expectedNative = api.memorySize(0);
    if (stateLength <= 0 || static_cast<size_t>(stateLength) > MAX_MACHINE_BYTES ||
            static_cast<size_t>(stateLength) != expectedState || nativeLength <= 0 ||
            static_cast<size_t>(nativeLength) > MAX_NATIVE_BYTES ||
            static_cast<size_t>(nativeLength) != expectedNative || !api.memoryData(0))
        return problem(env, "Pinned melonDS checkpoint lengths do not match the loaded core");
    try {
        std::vector<uint8_t> state(static_cast<size_t>(stateLength));
        std::vector<uint8_t> nativeSave(static_cast<size_t>(nativeLength));
        env->GetByteArrayRegion(stateArray, 0, stateLength, reinterpret_cast<jbyte*>(state.data()));
        if (env->ExceptionCheck()) return problem(env, "Cannot read checkpoint machine state");
        env->GetByteArrayRegion(nativeArray, 0, nativeLength, reinterpret_cast<jbyte*>(nativeSave.data()));
        if (env->ExceptionCheck()) return problem(env, "Cannot read checkpoint native save");
        if (!api.unserialize(state.data(), state.size()))
            return problem(env, "Pinned melonDS rejected checkpoint machine state");

        // melonDS state loading can roll EEPROM back through its native save buffer.
        // Reacquire that buffer after unserialize and install the selected N_state.
        size_t afterSize = api.memorySize(0);
        void* afterData = api.memoryData(0);
        if (!afterData || afterSize != nativeSave.size())
            return problem(env, "melonDS native save region changed after state restore");
        std::memcpy(afterData, nativeSave.data(), nativeSave.size());
        afterSize = api.memorySize(0);
        afterData = api.memoryData(0);
        if (!afterData || afterSize != nativeSave.size() ||
                std::memcmp(afterData, nativeSave.data(), nativeSave.size()) != 0)
            return problem(env, "melonDS native save readback mismatch after state restore");
        return nullptr;
    } catch (const std::bad_alloc&) {
        return problem(env, "Not enough memory for bounded melonDS state restore");
    }
}

#ifdef PLUMP_E4M_RUNTIME
// Frozen MELN 14.0 DS retail cartridge layout; no arbitrary state import.
// Validate embedded SRAM before invoking the core and check both exposed
// save memory and independently exposed main RAM after actual unserialization.
extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeDs_restoreCoherentCheckpoint(JNIEnv* env,jclass,
        jbyteArray stateArray,jbyteArray nativeArray) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!loaded || experimentalDldi || !stateArray || !nativeArray || !api.unserialize ||
            !api.serializeSize || !api.apiVersion || api.apiVersion()!=1)
        return problem(env,"Coherent cartridge state restore unavailable");
    const size_t n=env->GetArrayLength(stateArray), sn=env->GetArrayLength(nativeArray);
    if(n<16 || n>64u*1024*1024 || n!=api.serializeSize() || sn==0 || sn>1024u*1024 ||
            sn!=api.memorySize(0) || !api.memoryData(0))
        return problem(env,"Coherent checkpoint geometry mismatch");
    try {
        std::vector<uint8_t> state(n), nativeSave(sn);
        env->GetByteArrayRegion(stateArray,0,n,reinterpret_cast<jbyte*>(state.data()));
        if(env->ExceptionCheck()) return nullptr;
        env->GetByteArrayRegion(nativeArray,0,sn,reinterpret_cast<jbyte*>(nativeSave.data()));
        if(env->ExceptionCheck()) return nullptr;
        auto word=[&](size_t p)->uint32_t {
            return uint32_t(state[p]) | uint32_t(state[p+1])<<8 |
                   uint32_t(state[p+2])<<16 | uint32_t(state[p+3])<<24;
        };
        if(word(0)!=0x4e4c454d || word(4)!=14 || word(8)!=n)
            return problem(env,"Incompatible MELN state");
        const uint8_t* ram=nullptr;
        bool cart=false;
        for(size_t p=16;p<n;) {
            if(n-p<16) return problem(env,"Truncated MELN section");
            size_t len=word(p+4);
            if(len<16 || len>n-p) return problem(env,"Invalid MELN section length");
            if(word(p)==0x5343444e) {
                if(cart || len!=61+sn || word(p+39)!=sn ||
                        std::memcmp(state.data()+p+43,nativeSave.data(),sn))
                    return problem(env,"Embedded cartridge bytes do not match checkpoint pair");
                cart=true;
            }
            if(word(p)==0x4753444e) {
                if(ram || len<20+4u*1024*1024) return problem(env,"Invalid DS main RAM section");
                ram=state.data()+p+20;
            }
            p+=len;
        }
        if(!cart || !ram) return problem(env,"Required coherent state sections absent");
        if(!api.unserialize(state.data(),state.size()))
            return problem(env,"melonDS rejected coherent machine state");
        // Never overlay a native payload over machine state. The frozen core's
        // CartRetail::DoSavestate writes restored EEPROM to the Libretro save buffer.
        if(api.memorySize(0)!=sn || !api.memoryData(0) ||
                std::memcmp(api.memoryData(0),nativeSave.data(),sn))
            return problem(env,"Restored native cartridge memory differs from coherent pair");
        if(api.memorySize(2)!=4u*1024*1024 || !api.memoryData(2) ||
                std::memcmp(api.memoryData(2),ram,4u*1024*1024))
            return problem(env,"Restored DS main RAM differs from captured machine state");
        __android_log_print(ANDROID_LOG_INFO,"PlumpDS","E4P_RESTORE_VERIFIED nativeBytes=%zu mainRamBytes=%u",sn,4u*1024*1024);
        return nullptr;
    } catch (...) {
        return problem(env,"Coherent machine state restore failed");
    }
}
#endif

extern "C" JNIEXPORT jint JNICALL
Java_dev_plump_emulator_NativeDs_saveSize(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!loaded) return 0;
    const size_t size = api.memorySize(0);
    return size > static_cast<size_t>(INT32_MAX) ? -1 : static_cast<jint>(size);
}
extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeDs_restore(JNIEnv* env, jclass, jbyteArray bytes) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (!loaded || !bytes) return problem(env, "No loaded cartridge save");
    size_t capacity = api.memorySize(0);
    void* data = api.memoryData(0);
    if (!data || capacity == 0 || static_cast<size_t>(env->GetArrayLength(bytes)) != capacity)
        return problem(env, "Incompatible DS cartridge save size");
    env->GetByteArrayRegion(bytes, 0, static_cast<jsize>(capacity), static_cast<jbyte*>(data));
    return env->ExceptionCheck() ? problem(env, "Cannot restore DS cartridge data") : nullptr;
}
extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeDs_buttons(JNIEnv*, jclass, jint mask) { buttonMask = static_cast<uint32_t>(mask); }
extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeDs_touch(JNIEnv*, jclass, jboolean down, jint x, jint y) {
    // Libretro pointer is defined against the combined TOP+BOTTOM 256x384 frame.
    const auto px = static_cast<uint16_t>(ndsPointerCoordinate(x, 256));
    const auto py = static_cast<uint16_t>(ndsPointerCoordinate(y + 192, 384));
    touchState = (static_cast<uint64_t>(py) << 17) | (static_cast<uint64_t>(px) << 1) |
                 (down ? 1u : 0u);
}
extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeDs_topSurface(JNIEnv* env, jclass, jobject surface) {
    replaceWindow(env, surface, topWindow);
}
extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeDs_bottomSurface(JNIEnv* env, jclass, jobject surface) {
    replaceWindow(env, surface, lowerWindow);
}
extern "C" JNIEXPORT jint JNICALL
Java_dev_plump_emulator_NativeDs_drain(JNIEnv* env, jclass, jshortArray output) {
    if (!output) return 0;
    const size_t cap = env->GetArrayLength(output);
    std::vector<int16_t> samples;
    {
        std::lock_guard<std::mutex> lock(audioMutex);
        const size_t size = std::min(cap, audioCount) & ~static_cast<size_t>(1);
        samples.reserve(size);
        for (size_t i = 0; i < size; ++i) {
            samples.push_back(audioBuffer[audioRead]);
            audioRead = (audioRead + 1) % AUDIO_CAPACITY;
        }
        audioCount -= size;
    }
    if (!samples.empty()) env->SetShortArrayRegion(output, 0, samples.size(), samples.data());
    return samples.size();
}
extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeDs_clearAudio(JNIEnv*, jclass) { emptyAudio(); }
extern "C" JNIEXPORT jdouble JNICALL
Java_dev_plump_emulator_NativeDs_rate(JNIEnv*, jclass) { return fps; }
extern "C" JNIEXPORT jint JNICALL
Java_dev_plump_emulator_NativeDs_audioRate(JNIEnv*, jclass) { return audioRate; }
extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_NativeDs_stats(JNIEnv* env, jclass) {
    return env->NewStringUTF(("frames=" + std::to_string(videoFrames.load()) +
        " posted=" + std::to_string(postedFrames.load()) +
        " rejected=" + std::to_string(rejectedFrames.load())).c_str());
}
extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeDs_unload(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (api.handle) unload();
}
extern "C" JNIEXPORT void JNICALL
Java_dev_plump_emulator_NativeDs_shutdown(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(coreMutex);
    if (api.handle) {
        unload();
        api.deinit();
        dlclose(api.handle);
        api = {};
        needsCoreReset = false;
    }
#ifdef PLUMP_E3_DLDI_TEST
    experimentalDldi = false;
#endif
    std::lock_guard<std::mutex> surfaces(surfaceMutex);
    if (topWindow) { ANativeWindow_release(topWindow); topWindow = nullptr; }
    if (lowerWindow) { ANativeWindow_release(lowerWindow); lowerWindow = nullptr; }
}
