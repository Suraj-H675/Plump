#include <cassert>
#include <cstddef>
#include <cstdio>

#if defined(PLUMP_TEST_DS_PCM)
#include "nds_host.cpp"
static void reset() { emptyAudio(); }
static void feed(const int16_t* p, size_t n) { appendAudio(p, n); }
static jint drain(JNIEnv* env, jshortArray destination) {
    return Java_dev_plump_emulator_NativeDs_drain(env, nullptr, destination);
}
static const char host[] = "DS";
#else
#include "plump_host.cpp"
static void reset() { clearAudio(); }
static void feed(const int16_t* p, size_t n) { pushAudio(p, n); }
static jint drain(JNIEnv* env, jshortArray destination) {
    return Java_dev_plump_emulator_NativeCore_drainAudio(env, nullptr, destination);
}
static const char host[] = "mGBA";
#endif

// These rings and JNI adapter functions are real. No game, Android UI or audio device is used.
extern "C" int __android_log_print(int, const char*, const char*, ...) { return 0; }
extern "C" ANativeWindow* ANativeWindow_fromSurface(JNIEnv*, jobject) { return nullptr; }
extern "C" void ANativeWindow_release(ANativeWindow*) {}
extern "C" int ANativeWindow_setBuffersGeometry(ANativeWindow*, int, int, int) { return -1; }
extern "C" int ANativeWindow_lock(ANativeWindow*, ANativeWindow_Buffer*, void*) { return -1; }
extern "C" int ANativeWindow_unlockAndPost(ANativeWindow*) { return -1; }

static bool denyNativeAllocations = false;
extern "C" void* __real__Znwm(size_t);
extern "C" void* __wrap__Znwm(size_t size) {
    if (denyNativeAllocations) throw std::bad_alloc{};
    return __real__Znwm(size);
}

struct Destination {
    jsize count;
    jsize copied = 0;
    std::array<jshort, 4096> values{};
};
static jsize JNICALL sizeOf(JNIEnv*, jarray a) {
    return reinterpret_cast<Destination*>(a)->count;
}
static void JNICALL copySamples(JNIEnv*, jshortArray a, jsize start, jsize size, const jshort* values) {
    auto* sink = reinterpret_cast<Destination*>(a);
    assert(start == 0 && size > 0 && size <= sink->count && size % 2 == 0);
    std::copy_n(values, size, sink->values.begin());
    sink->copied = size;
}
static jint guardedDrain(JNIEnv* env, Destination& sink) {
    sink.copied = 0;
    denyNativeAllocations = true;
    try {
        const jint count = drain(env, reinterpret_cast<jshortArray>(&sink));
        denyNativeAllocations = false;
        assert(count == sink.copied);
        return count;
    } catch (const std::bad_alloc&) {
        denyNativeAllocations = false;
        return -1;
    }
}

int main() {
    JNINativeInterface_ jni{};
    jni.GetArrayLength = sizeOf;
    jni.SetShortArrayRegion = copySamples;
    JNIEnv env{&jni};
    Destination sink{3};
    constexpr std::array<int16_t, 6> stereo{11, -11, 22, -22, 33, -33};
    reset();
    assert(drain(&env, nullptr) == 0 && guardedDrain(&env, sink) == 0);
    feed(stereo.data(), stereo.size());
    if (guardedDrain(&env, sink) < 0) {
        std::fprintf(stderr, "%s: std::bad_alloc escaped exact JNI audio drain\n", host);
        return 1;
    }
    assert(sink.copied == 2 && sink.values[0] == 11 && sink.values[1] == -11);
    sink.count = 1;
    assert(guardedDrain(&env, sink) == 0);
    sink.count = 4;
    assert(guardedDrain(&env, sink) == 4);
    assert(std::equal(stereo.begin()+2, stereo.end(), sink.values.begin()));

    // Prefill all but one stereo pair, then drain until the read index is near ring wrap.
    reset();
    std::array<int16_t, AUDIO_CAPACITY - 2> zeros{};
    zeros[zeros.size()-2] = 71;
    zeros.back() = -71;
    feed(zeros.data(), zeros.size());
    sink.count = 2048;
    for (size_t drained = 0; drained + 2048 < zeros.size(); drained += 2048)
        assert(guardedDrain(&env, sink) == 2048);
    sink.count = 2044;
    assert(guardedDrain(&env, sink) == 2044);
    feed(stereo.data(), stereo.size());
    sink.count = 8;
    assert(guardedDrain(&env, sink) == 8);
    assert(sink.values[0] == 71 && sink.values[1] == -71);
    assert(std::equal(stereo.begin(), stereo.end(), sink.values.begin()+2));

    std::array<int16_t, 3000> oversized{};
    for (size_t i = 0; i < oversized.size(); ++i) oversized[i] = static_cast<int16_t>(i);
    feed(oversized.data(), oversized.size());
    sink.count = 4096;
    assert(guardedDrain(&env, sink) == 2048);
    assert(std::equal(oversized.begin(), oversized.begin()+2048, sink.values.begin()));
    assert(guardedDrain(&env, sink) == 952);
    assert(std::equal(oversized.begin()+2048, oversized.end(), sink.values.begin()));
    feed(stereo.data(), stereo.size());
    reset();
    assert(guardedDrain(&env, sink) == 0);
    std::printf("%s: allocation-free empty/odd/chunked/wrapped/stereo/clear OK\n", host);
}
