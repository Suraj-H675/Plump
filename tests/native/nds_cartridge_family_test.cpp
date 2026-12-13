// Host tests for header routing and real JNI early return; no emulator is initialized.
// Two existing declarations are used only in optional Android flavors.
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wunused-parameter"
#pragma GCC diagnostic ignored "-Wunused-function"
#include "../../app/src/main/cpp/nds_host.cpp"
#pragma GCC diagnostic pop
#include <cassert>
#include <fstream>
#include <sstream>
#include <stdexcept>
#include <unordered_map>

extern "C" ANativeWindow* ANativeWindow_fromSurface(JNIEnv*, jobject) { return nullptr; }
extern "C" void ANativeWindow_release(ANativeWindow*) {}
extern "C" int ANativeWindow_setBuffersGeometry(ANativeWindow*, int, int, int) { return -1; }
extern "C" int ANativeWindow_lock(ANativeWindow*, ANativeWindow_Buffer*, void*) { return -1; }
extern "C" int ANativeWindow_unlockAndPost(ANativeWindow*) { return -1; }
extern "C" int __android_log_print(int, const char*, const char*, ...) { return 0; }

namespace {
using plump::nds::CartridgeFamily;
const std::unordered_map<std::string, CartridgeFamily> expected{
    {"DS", CartridgeFamily::DS},
    {"DS_COMPATIBLE_TWL", CartridgeFamily::DS_COMPATIBLE_TWL},
    {"DSI_ONLY", CartridgeFamily::DSI_ONLY},
    {"DSI_NAND", CartridgeFamily::DSI_NAND},
    {"UNKNOWN_UNIT", CartridgeFamily::UNKNOWN_UNIT},
    {"INVALID_SIZE", CartridgeFamily::INVALID_SIZE},
};

void put32(std::vector<uint8_t>& bytes, size_t offset, uint32_t value) {
    if (offset + 4 > bytes.size()) return;
    for (unsigned i = 0; i < 4; ++i) bytes[offset + i] = static_cast<uint8_t>(value >> (i * 8));
}

void refusedWithoutRetiring(JNIEnv* env, jbyteArray incoming, const char* reason) {
    // Sentinels represent the existing host at the call boundary only.
    // No rendering, actual native game or save data is implied by this test.
    static int existingHandle;
    api.handle = &existingHandle;
    api.unload = [] { throw std::logic_error("refused input reached a destructive core transition"); };
    api.deinit = api.unload;
    loaded = true;
    needsCoreReset = true;
    const std::vector<uint8_t> previous{0xa0, 0xb1};
    rom = previous;
    videoFrames = 9;
    buttonMask = 1;
    const jstring error = Java_dev_plump_emulator_NativeDs_load(env, nullptr, incoming);
    assert(error && !env->ExceptionCheck());
    const char* text = env->GetStringUTFChars(error, nullptr);
    assert(text && std::string(text) == reason);
    env->ReleaseStringUTFChars(error, text);
    env->DeleteLocalRef(error);
    assert(api.handle == &existingHandle && loaded && needsCoreReset && rom == previous);
    assert(videoFrames == 9 && buttonMask == 1);
}
struct FakeDsLoad {
    size_t systemRam = 0;
    bool accepts = true;
    unsigned loads = 0, unloads = 0, init = 0, deinit = 0, sizes = 0, av = 0, frames = 0;
} fakeDs;

bool requirePlayableCoreAfterAcceptance(JNIEnv* env) {
    api = {};
    api.handle = &fakeDs;
    api.load = [](const GameInfo*) { ++fakeDs.loads; return fakeDs.accepts; };
    api.unload = [] { ++fakeDs.unloads; };
    api.memorySize = [](unsigned id) -> size_t {
        if (id == 2) { ++fakeDs.sizes; return fakeDs.systemRam; }
        assert(id == 0);
        return 0; // Valid no-SRAM cartridges still expose main RAM.
    };
    api.avInfo = [](AvInfo* info) {
        ++fakeDs.av;
        info->geometry.baseWidth = 256;
        info->geometry.baseHeight = 384;
    };
    api.run = [] { ++fakeDs.frames; };
    api.init = [] { ++fakeDs.init; };
    api.deinit = [] { ++fakeDs.deinit; };
    api.setEnvironment = [](Environment) {};
    api.setVideo = [](Video) {};
    api.setAudio = [](Audio) {};
    api.setAudioBatch = [](AudioBatch) {};
    api.setPoll = [](Poll) {};
    api.setInput = [](Input) {};

    const auto input = env->NewByteArray(static_cast<jsize>(plump::nds::minRomBytes));
    assert(input);
    jstring error = Java_dev_plump_emulator_NativeDs_load(env, nullptr, input);
    if (!error) {
        std::fprintf(stderr, "DS native load accepted an error screen as a playable game\n");
        return false;
    }
    assert(!env->ExceptionCheck());
    const char* text = env->GetStringUTFChars(error, nullptr);
    assert(text && std::string(text).find("playable DS console") != std::string::npos);
    env->ReleaseStringUTFChars(error, text);
    env->DeleteLocalRef(error);
    assert(!loaded && needsCoreReset && rom.empty() && fakeDs.unloads == 1 && fakeDs.av == 0);
    Java_dev_plump_emulator_NativeDs_frame(env, nullptr);
    assert(fakeDs.frames == 0 && fakeDs.sizes == 1);

    fakeDs.systemRam = 4 * 1024 * 1024;
    assert(!Java_dev_plump_emulator_NativeDs_load(env, nullptr, input));
    assert(loaded && fakeDs.loads == 2 && fakeDs.init == 1 && fakeDs.deinit == 1 && fakeDs.unloads == 1);
    assert(fakeDs.sizes == 2 && fakeDs.av == 1);
    assert(Java_dev_plump_emulator_NativeDs_saveSize(env, nullptr) == 0);
    Java_dev_plump_emulator_NativeDs_frame(env, nullptr);
    assert(fakeDs.frames == 1);
    Java_dev_plump_emulator_NativeDs_unload(env, nullptr);

    fakeDs.accepts = false;
    error = Java_dev_plump_emulator_NativeDs_load(env, nullptr, input);
    assert(error && !loaded && fakeDs.unloads == 3 && fakeDs.sizes == 2);
    env->DeleteLocalRef(error);
    env->DeleteLocalRef(input);
    api = {};
    std::puts("PASS DS load distinguishes error-screen success, real no-SRAM shape, and failed core load");
    return true;
}
} // namespace

int main(int argc, char** argv) {
    assert(argc == 2);
    std::ifstream fixtures(argv[1]);
    assert(fixtures);
    JavaVMInitArgs vmArgs{};
    vmArgs.version = JNI_VERSION_1_6;
    JavaVM* jvm = nullptr;
    JNIEnv* env = nullptr;
    assert(JNI_CreateJavaVM(&jvm, reinterpret_cast<void**>(&env), &vmArgs) == JNI_OK);

    if (!requirePlayableCoreAfterAcceptance(env)) return 1;

    unsigned cases = 0, rejects = 0;
    for (std::string line; std::getline(fixtures, line);) {
        if (line.empty() || line.front() == '#') continue;
        std::istringstream fields(line);
        std::string id, gameCode, family;
        unsigned size, unit, flags, title, arm9;
        assert(fields >> id >> size >> std::hex >> unit >> flags >> title >> arm9 >> gameCode >> family);
        assert(size >= 0x24 && gameCode.size() == 4);
        std::vector<uint8_t> data(size);
        data[0x12] = static_cast<uint8_t>(unit);
        data[0x1c] = static_cast<uint8_t>(flags);
        put32(data, 0x234, title);
        put32(data, 0x20, arm9);
        std::copy(gameCode.begin(), gameCode.end(), data.begin() + 0x0c);
        const auto actual = plump::nds::inspect(data.data(), data.size());
        if (actual != expected.at(family)) {
            std::fprintf(stderr, "Unexpected classified route: %s\n", id.c_str());
            return 1;
        }
        if (const char* reason = plump::nds::refusal(actual)) {
            const auto input = env->NewByteArray(static_cast<jsize>(data.size()));
            assert(input);
            env->SetByteArrayRegion(input, 0, static_cast<jsize>(data.size()),
                    reinterpret_cast<const jbyte*>(data.data()));
            assert(!env->ExceptionCheck());
            refusedWithoutRetiring(env, input, reason);
            env->DeleteLocalRef(input);
            ++rejects;
        }
        ++cases;
    }
    const char* invalid = plump::nds::refusal(CartridgeFamily::INVALID_SIZE);
    refusedWithoutRetiring(env, nullptr, invalid);
    assert(cases >= 18 && rejects > 0 && jvm->DestroyJavaVM() == JNI_OK);
    std::printf("PASS %u shared header cases, %u JNI refusals that preserve the current host\n",
            cases, rejects + 1);
}
