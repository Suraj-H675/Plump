// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only: fail actual C++ allocations in this thread by stack site/ordinal.
// No interposition or fault configuration is linked into the Android candidate.
#include <cstdlib>
#include <new>
#include <execinfo.h>
#include <dlfcn.h>
#include <unistd.h>
#include <cstdio>
#include <cstring>
#include <cstdint>

namespace {
struct Allocation { void* ptr; size_t size; };
constexpr unsigned Capacity = 32768;
thread_local Allocation live[Capacity]{};
thread_local const char* site;
thread_local unsigned ordinal, hits, matches, tracked, overflow;
thread_local bool tracing, persistent, armed, failed, recording;
thread_local bool busy, c_alloc;
void stack(void** frames,int count) {
    backtrace_symbols_fd(frames,count,STDERR_FILENO);
}
bool decide(size_t size,const char* kind) {
    if (!armed || busy || (c_alloc != (strcmp(kind,"malloc")==0))) return false;
    busy=true;
    void* frames[48];int count=backtrace(frames,48);
    bool match=false;
    for (int i=1;i<count;i++) {
        Dl_info info{};
        if (dladdr(frames[i],&info) && info.dli_fname &&
            strstr(info.dli_fname,"melondsds_libretro") &&
            true) {
            if (tracing || (info.dli_sname && strstr(info.dli_sname,site+(site[0]=='@')))) match=true;
            if (site[0]=='@') break;
        }
    }
    if (match) ++matches;
    bool inject=(match && matches==ordinal) || (persistent && failed);
    if (tracing && match) {
        dprintf(2,"TRACE_ALLOC ordinal=%u size=%zu kind=%s\n",matches,size,kind);
        stack(frames,count>13?13:count);
    }
    if (inject) {
        ++hits;
        if (!failed) {
            dprintf(2,"INJECT_ALLOC ordinal=%u size=%zu kind=%s site=%s persistent=%d\n",matches,size,kind,site,persistent);
            stack(frames,count);
        }
        failed=true;
    }
    busy=false;
    return inject;
}
void remember(void* p,size_t size) {
    if (!recording || busy || !p) return;
    for (auto& entry:live) if (!entry.ptr) {entry={p,size};++tracked;return;}
    ++overflow;
}
void forget(void* p) {
    if (!recording || !p) return;
    for (auto& entry:live) if (entry.ptr==p) {entry={};--tracked;return;}
}
void* allocate(size_t size,const char* kind) {
    if (decide(size,kind)) throw std::bad_alloc();
    if (void* p=malloc(size?size:1)) {remember(p,size);return p;}
    throw std::bad_alloc();
}
void release(void* p) noexcept {forget(p);free(p);}
}
extern "C" void plump_fault_arm_site(const char* name,unsigned nth,int persist,int trace) {
    void* frames[16];backtrace(frames,16);
    c_alloc=strncmp(name,"C:",2)==0;site=name+(c_alloc?2:0);ordinal=nth;hits=matches=tracked=overflow=0;
    for(auto& entry:live)entry={};
    tracing=trace;persistent=persist;failed=false;recording=true;armed=true;
}
extern "C" unsigned plump_fault_disarm_site() {armed=false;return hits;}
extern "C" unsigned plump_fault_matches() {return matches;}
extern "C" unsigned plump_fault_live() {
    dprintf(2,"LIVE_CPP_ALLOCATIONS count=%u overflow=%u\n",tracked,overflow);
    for(auto& e:live) if(e.ptr)dprintf(2,"LIVE_CPP size=%zu\n",e.size);
    recording=false;
    return overflow?UINT32_MAX:tracked;
}
void* operator new(size_t size) {return allocate(size,"scalar");}
void* operator new[](size_t size) {return allocate(size,"array");}
void operator delete(void* p) noexcept {release(p);}
void operator delete[](void* p) noexcept {release(p);}
void operator delete(void* p,size_t) noexcept {release(p);}
void operator delete[](void* p,size_t) noexcept {release(p);}

// Host glibc-only null-return fault at selected C allocation sites. The
// interposer itself never routes C++ operator new through this selector.
extern "C" void* __libc_malloc(size_t) noexcept;
extern "C" void* malloc(size_t size) noexcept {
    if (decide(size,"malloc")) return nullptr;
    return __libc_malloc(size);
}
extern "C" unsigned plump_fault_hits() {return hits;}
