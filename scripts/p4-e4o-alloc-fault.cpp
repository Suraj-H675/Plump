// SPDX-License-Identifier: GPL-3.0-or-later
// Host-only, LD_PRELOAD one-shot allocator fault. Never linked into APK.
#include <atomic>
#include <cstdlib>
#include <new>
#include <execinfo.h>
#include <unistd.h>
#include <cstdio>

static thread_local size_t target;
static thread_local unsigned remaining, hits;
extern "C" void plump_fault_arm(size_t size, unsigned ordinal) {
    void* warm[32]; backtrace(warm,32);
    target=size;remaining=ordinal;hits=0;
}
extern "C" unsigned plump_fault_disarm() {
    remaining=0;target=0;return hits;
}
void* operator new[](size_t size) {
    if(remaining && size==target && --remaining==0) {
        ++hits;
        char buf[96];
        int n=snprintf(buf,sizeof(buf),"PLUMP_INJECT_NEW_ARRAY size=%zu\n",size);
        if(n>0)write(STDERR_FILENO,buf,n);
        void* frames[32];int count=backtrace(frames,32);
        backtrace_symbols_fd(frames,count,STDERR_FILENO);
        throw std::bad_alloc();
    }
    if(void* p=malloc(size?size:1))return p;
    throw std::bad_alloc();
}
