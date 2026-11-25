// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include "ds_runtime_proof.hpp"
namespace {
void fail(JNIEnv* env,const char* reason) {
    if(!env->ExceptionCheck()) { auto cls=env->FindClass("java/io/IOException"); if(cls)env->ThrowNew(cls,reason); }
}
plump::dsproof::Result input(JNIEnv* env,jbyteArray raw,bool patch) {
    if(!raw)throw std::runtime_error("Missing ROM");
    auto size=env->GetArrayLength(raw);
    auto bytes=std::make_unique<melonDS::u8[]>(plump::dsproof::paddedSize(size));
    env->GetByteArrayRegion(raw,0,size,reinterpret_cast<jbyte*>(bytes.get()));
    if(env->ExceptionCheck())throw std::runtime_error("ROM copy failed");
    return plump::dsproof::inspectOwned(std::move(bytes),size,patch);
}
}
extern "C" JNIEXPORT jintArray JNICALL
Java_dev_plump_emulator_E4MAdmission_nativeInspect(JNIEnv* env,jclass,jbyteArray raw) {
    try {
        auto r=input(env,raw,false);
        jint values[]={r.mode,static_cast<jint>(r.sram),static_cast<jint>(r.padded)};
        auto result=env->NewIntArray(3);
        if(result)env->SetIntArrayRegion(result,0,3,values);
        return result;
    } catch(const std::exception& e){fail(env,e.what());return nullptr;} catch(...){fail(env,"Unknown native admission failure");return nullptr;}
}
extern "C" JNIEXPORT jstring JNICALL
Java_dev_plump_emulator_E4MAdmission_nativePatchedSha(JNIEnv* env,jclass cls,jbyteArray raw) {
    try {
        auto r=input(env,raw,true);
        auto hash=env->GetStaticMethodID(cls,"digestPatched","(Ljava/nio/ByteBuffer;)Ljava/lang/String;");
        if(!hash || env->ExceptionCheck())return nullptr;
        auto buffer=env->NewDirectByteBuffer(const_cast<melonDS::u8*>(r.injected->GetROM()),r.padded);
        if(!buffer || env->ExceptionCheck())return nullptr;
        // Synchronous digest only; the view cannot escape this call.
        return static_cast<jstring>(env->CallStaticObjectMethod(cls,hash,buffer));
    } catch(const std::exception& e){fail(env,e.what());return nullptr;} catch(...){fail(env,"Unknown native admission failure");return nullptr;}
}
