// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include "ds_runtime_proof.hpp"
namespace {
void fail(JNIEnv* env,const char* reason) {
    if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"),reason);
}
std::vector<melonDS::u8> input(JNIEnv* env,jbyteArray raw) {
    if(!raw)throw std::runtime_error("Missing ROM");
    auto size=env->GetArrayLength(raw);
    if(size<4096 || size>64*1024*1024)throw std::runtime_error("ROM size outside bounded DS scope");
    std::vector<melonDS::u8> bytes(size);
    env->GetByteArrayRegion(raw,0,size,reinterpret_cast<jbyte*>(bytes.data()));
    if(env->ExceptionCheck())throw std::runtime_error("ROM copy failed");
    return bytes;
}
}
extern "C" JNIEXPORT jintArray JNICALL
Java_dev_plump_emulator_E4MAdmission_nativeInspect(JNIEnv* env,jclass,jbyteArray raw) {
    try {
        auto bytes=input(env,raw);
        auto r=plump::dsproof::inspect(bytes.data(),bytes.size(),false);
        jint values[]={r.mode,static_cast<jint>(r.sram),static_cast<jint>(r.padded)};
        auto result=env->NewIntArray(3);
        if(result)env->SetIntArrayRegion(result,0,3,values);
        return result;
    } catch(const std::exception& e){fail(env,e.what());return nullptr;}
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_plump_emulator_E4MAdmission_nativePatched(JNIEnv* env,jclass,jbyteArray raw) {
    try {
        auto bytes=input(env,raw);
        auto r=plump::dsproof::inspect(bytes.data(),bytes.size(),true);
        auto result=env->NewByteArray(static_cast<jsize>(r.injected.size()));
        if(result)env->SetByteArrayRegion(result,0,static_cast<jsize>(r.injected.size()),reinterpret_cast<const jbyte*>(r.injected.data()));
        return result;
    } catch(const std::exception& e){fail(env,e.what());return nullptr;}
}
