// Actual JNI, pinned host Libretro core, and a strided stand-in for ANativeWindow.
// A posted pixel here is not an Android compositor or device acceptance claim.
#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <cassert>
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

constexpr uint32_t untouched = 0x01234567;
struct ANativeWindow {
    int w=0, h=0, allocationStride=0, reportedStride=0, format=0, configured=0, posts=0;
    bool refuseGeometry=false;
    std::vector<uint32_t> pixels;
} surface;

extern "C" ANativeWindow* ANativeWindow_fromSurface(JNIEnv*, jobject) { return &surface; }
extern "C" void ANativeWindow_release(ANativeWindow*) {}
extern "C" int ANativeWindow_setBuffersGeometry(ANativeWindow* s, int w, int h, int format) {
    if (s->refuseGeometry) return -1;
    s->w=w; s->h=h; s->reportedStride=s->allocationStride=w+3; s->format=format;
    s->pixels.assign(static_cast<size_t>(s->allocationStride)*h, untouched);
    ++s->configured;
    return 0;
}
extern "C" int ANativeWindow_lock(ANativeWindow* s, ANativeWindow_Buffer* b, void*) {
    b->width=s->w; b->height=s->h; b->format=s->format; b->stride=s->reportedStride;
    b->bits=s->pixels.data();
    return 0;
}
extern "C" int ANativeWindow_unlockAndPost(ANativeWindow* s) { ++s->posts; return 0; }
extern "C" int __android_log_print(int, const char*, const char*, ...) { return 0; }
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
static void observeRomCopy(jsize bytes) {
    assert(bytes >= 192 && !observedRomAllocation);
    observedRomSize = static_cast<size_t>(bytes);
    observedRomReleased = false;
}
static bool romCopyIsReleased() {
    observedRomSize = 0;
    if (observedRomReleased && !observedRomAllocation) return true;
    std::fprintf(stderr, "frontend retained its redundant native ROM allocation after mGBA opened the cartridge\n");
    return false;
}

#include "plump_host.cpp"

#define N(name) Java_dev_plump_emulator_NativeCore_##name
using Bytes=std::vector<uint8_t>;
static Bytes file(const std::string& path) {
    std::ifstream in(path,std::ios::binary); assert(in);
    return Bytes(std::istreambuf_iterator<char>(in), {});
}
static jbyteArray array(JNIEnv* e,const Bytes& b) {
    jbyteArray result=e->NewByteArray(static_cast<jsize>(b.size())); assert(result);
    e->SetByteArrayRegion(result,0,static_cast<jsize>(b.size()),reinterpret_cast<const jbyte*>(b.data()));
    assert(!e->ExceptionCheck());
    return result;
}
static void headerChecksum(Bytes& b) {
    uint8_t sum=0;
    for (size_t i=0x134;i<=0x14c;++i) sum=static_cast<uint8_t>(sum-b[i]-1);
    b[0x14d]=sum;
}
static uint32_t frames(JNIEnv* e, bool press=false) {
    const auto before=submittedVideo.load();
    N(setButtons)(e,nullptr,press ? 1<<8 : 0);
    for (int i=0;i<45;++i) N(runFrame)(e,nullptr);
    assert(submittedVideo.load()==before+45);
    for (int y=0;y<surface.h;++y)
        for (int x=surface.w;x<surface.allocationStride;++x)
            assert(surface.pixels[y*surface.allocationStride+x]==untouched);
    return surface.pixels.front();
}
int main(int argc, char** argv) {
    assert(argc==2);
    const std::string root=std::string(argv[1])+"/";
    JavaVMInitArgs args{}; args.version=JNI_VERSION_1_6;
    JavaVM* vm=nullptr; JNIEnv* e=nullptr;
    assert(JNI_CreateJavaVM(&vm,reinterpret_cast<void**>(&e),&args)==JNI_OK);
    assert(!N(hasNoBattery)(e,nullptr));
    const auto gba=array(e,file(root+"gba.rom"));
    assert(N(classifyRom)(e,nullptr,gba)==0);
    assert(!N(initialize)(e,nullptr));
    const auto attached=reinterpret_cast<jobject>(&surface);
    N(setSurface)(e,nullptr,attached);
    assert(surface.configured==0);
    assert(N(classifyRom)(e,nullptr,gba)==1);
    observeRomCopy(e->GetArrayLength(gba));
    assert(!N(loadGame)(e,nullptr,gba) && !N(hasNoBattery)(e,nullptr));
    if (!romCopyIsReleased()) return 1;
    assert(surface.w==240 && surface.h==160);
    frames(e);
    const auto plain=file(root+"gb-plain.rom");
    const auto originalPosts=submittedVideo.load();
    const auto originalPixels=surface.pixels;
    const auto originalSramSize=core.memorySize(0);
    const auto* originalSramAddress=static_cast<const uint8_t*>(core.memoryData(0));
    assert(originalSramAddress && originalSramSize>0);
    const Bytes originalSram(originalSramAddress, originalSramAddress+originalSramSize);
    const auto originalGameIsIntact=[&] {
        return gameLoaded && hasRunFrame && loadedCartridge==Cartridge::Gba &&
                submittedVideo.load()==originalPosts && surface.pixels==originalPixels &&
                core.memorySize(0)==originalSram.size() && core.memoryData(0)==originalSramAddress &&
                std::memcmp(originalSramAddress,originalSram.data(),originalSram.size())==0;
    };
    const auto reject=[&](const Bytes& bytes) {
        const auto b=array(e,bytes);
        assert(N(classifyRom)(e,nullptr,b)==0);
        for(int k=0;k<=3;++k) assert(N(loadClassifiedGame)(e,nullptr,b,k));
        assert(originalGameIsIntact());
    };
    reject(Bytes(16)); reject(Bytes(32768));
    { auto b=plain; b[3]=0xea; b[0xb2]=0x96; reject(b); } // both pinned recognizers match
    { auto b=plain; b[0x146]=3; b[0x14b]=0x33; headerChecksum(b); reject(b); } // monochrome SGB
    for (unsigned type : {2, 8, 9, 15, 16, 255}) { auto b=plain; b[0x147]=type; headerChecksum(b); reject(b); }
    { auto b=plain; b[b.size()-64+6]=1; reject(b); }       // GBX adds RTC
    { auto b=plain; b[b.size()-64+4]=1; reject(b); }       // contradictory battery flag
    { auto b=plain; b[b.size()-64+15]=4; reject(b); }      // contradictory declared RAM
    { auto b=plain; b[b.size()-64+16]=1; reject(b); }      // unverified mapper parameters
    { auto b=plain; b[b.size()-64+11]=1; reject(b); }      // contradictory ROM size
    { auto b=plain; b[0x149]=2; headerChecksum(b); reject(b); }               // volatile RAM in plain cart
    { auto b=plain; b[0x134]^=1; reject(b); }                // stale checksum
    { auto b=plain; b[0x148]=6; headerChecksum(b); reject(b); }
    { auto b=plain; b.resize(b.size()-64); reject(b); }      // unknown/implicit mapper
    // Original synthetic header matching a built-in RTC override despite ROM-only metadata.
    { auto b=plain; const uint8_t entry[] = {0x55,0xe1,0x67,0x2};
      std::copy(std::begin(entry),std::end(entry),b.begin()+0x100);
      assert(core.checksum(b.data()+0x100,0x50)==0x232a067d); reject(b); }
    assert(!N(classifyRom)(e,nullptr,nullptr) && N(loadClassifiedGame)(e,nullptr,nullptr,2));
    auto d=array(e,plain);
    assert(N(loadGame)(e,nullptr,d) && N(loadClassifiedGame)(e,nullptr,d,3));
    assert(originalGameIsIntact());
    frames(e); // The original core still advances after all refusals.
    for (int kind : {2,3}) {
        std::string console=kind==2 ? "gb" : "gbc";
        for (bool battery : {false,true}) {
            const auto b=array(e,file(root+console+(battery?"-battery.rom":"-plain.rom")));
            assert(N(classifyRom)(e,nullptr,b)==kind);
            observeRomCopy(e->GetArrayLength(b));
            assert(!N(loadClassifiedGame)(e,nullptr,b,kind));
            assert(romCopyIsReleased());
            assert(surface.w==160 && surface.h==144 && N(hasNoBattery)(e,nullptr)==!battery);
            assert(N(saveRamSize)(e,nullptr)==(battery?8192:0));
            assert(N(restoreSaveRamChecked)(e,nullptr,e->NewByteArray(32768))); // no GBA padding
            auto released=frames(e), pressed=frames(e,true), releasedAgain=frames(e);
            assert(released!=pressed && releasedAgain==released);
            auto save=N(snapshotSaveRam)(e,nullptr);
            if (battery) {
                assert(save && e->GetArrayLength(save)==8192);
                jbyte first=0; e->GetByteArrayRegion(save,0,1,&first); assert(first==1);
                N(unloadGame)(e,nullptr); assert(!N(hasNoBattery)(e,nullptr));
                observeRomCopy(e->GetArrayLength(b));
                assert(!N(loadClassifiedGame)(e,nullptr,b,kind));
                assert(romCopyIsReleased());
                assert(!N(restoreSaveRamChecked)(e,nullptr,save));
                frames(e);
                auto again=N(snapshotSaveRam)(e,nullptr);
                e->GetByteArrayRegion(again,0,1,&first); assert(first==2);
            } else assert(!save);
        }
    }
    // Valid source with invalid destination must never affect its bytes or post counter.
    std::vector<uint16_t> pixel(160*144,0xffff);
    auto prior=submittedVideo.load(); auto pixels=surface.pixels;
    surface.reportedStride=159; video(pixel.data(),160,144,320);
    surface.reportedStride=surface.allocationStride;
    video(pixel.data(),240,160,480); video(pixel.data(),160,144,319); video(nullptr,160,144,320);
    video(pixel.data(),160,144,514);
    assert(submittedVideo.load()==prior && pixels==surface.pixels);
    N(setSurface)(e,nullptr,nullptr); N(runFrame)(e,nullptr); assert(submittedVideo.load()==prior);
    surface.refuseGeometry=true; N(setSurface)(e,nullptr,attached); N(runFrame)(e,nullptr);
    assert(submittedVideo.load()==prior);
    surface.refuseGeometry=false; N(setSurface)(e,nullptr,attached); frames(e);
    assert(!N(loadClassifiedGame)(e,nullptr,gba,1) && surface.w==240 && surface.h==160);
    frames(e);
    N(unloadGame)(e,nullptr); assert(!N(hasNoBattery)(e,nullptr));
    N(shutdown)(e,nullptr); assert(!e->ExceptionCheck());
    puts("PASS JNI: GBA/GB/GBC admission, rejected candidates preserve active GBA; GB/GBC input pixels and 8-KiB save reopen; mode/surface guards");
    return vm->DestroyJavaVM()!=JNI_OK;
}
