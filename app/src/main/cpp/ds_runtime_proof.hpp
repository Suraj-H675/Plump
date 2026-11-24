// SPDX-License-Identifier: GPL-3.0-or-later
// Bounded, storage-free admission using the exact linked melonDS implementation.
#pragma once
#include "NDSCart.h"
#include "NDSCart/CartSD.h"
#include "NDSCart/melonDLDI.h"
#include "Utils.h"
#include <cstring>
#include <stdexcept>
#include <vector>

namespace melonDS::NDSCart {
bool ValidateROM(u32, NDSHeader&);
bool ReadROMParams(u32, ROMListEntry*);
}

namespace plump::dsproof {
using namespace melonDS;
enum Mode { Cartridge=1, PlainHomebrew=2, DldiCandidate=3 };
struct Result {
    Mode mode;
    u32 sram;
    u32 padded;
    std::unique_ptr<NDSCart::CartCommon> injected;
};
class Oracle final : public NDSCart::CartSD {
public:
    using CartSD::CartSD;
    void patch() { ApplyDLDIPatch(melonDLDI,sizeof(melonDLDI),false); }
};
inline void require(bool ok,const char* reason) { if(!ok) throw std::runtime_error(reason); }
inline u32 le32(const u8* p) {
    return u32(p[0]) | u32(p[1])<<8 | u32(p[2])<<16 | u32(p[3])<<24;
}
inline u16 crc16(const u8* p,size_t n) {
    u16 crc=0xffff;
    for(size_t i=0;i<n;i++) { crc^=p[i]; for(int k=0;k<8;k++) crc=(crc>>1)^((crc&1)?0xa001:0); }
    return crc;
}
inline bool span(u32 offset,u32 count,size_t length) {
    return offset<=length && (!count || (offset>=0x200 && uint64_t(offset)+count<=length));
}
inline bool memory(u32 entry,u32 base,u32 size,bool arm7) {
    uint64_t end=uint64_t(base)+size;
    return size && (entry&~1U)>=base && (entry&~1U)<end &&
        ((base>=0x02000000 && end<=0x02400000) ||
         (arm7 && base>=0x037f8000 && end<=0x03810000));
}
inline u32 paddedSize(size_t length) {
    require(length>=4096 && length<=64U*1024*1024,"ROM size outside bounded DS scope");
    u32 n=1;while(n<length)n*=2;return n;
}
// Own the already zero-padded buffer; upstream's noexcept padding then
// performs no allocation. All large allocations are in a throwing caller.
inline Result inspectOwned(std::unique_ptr<u8[]> owned,size_t length,bool makeProof) {
    const u8* raw=owned.get();
    require(raw && length>=4096 && length<=64U*1024*1024,"ROM size outside bounded DS scope");
    static_assert(sizeof(NDSHeader)<=4096);
    NDSHeader h{};
    std::memcpy(&h,raw,sizeof(h));
    require(h.UnitCode==0 || h.UnitCode==2,"DSi-exclusive or unknown hardware mode");
    require(crc16(raw,0x15e)==h.HeaderCRC16,"Header CRC mismatch");
    require(h.ARM9Size>=12 && h.ARM7Size && span(h.ARM9ROMOffset,h.ARM9Size,length) &&
        span(h.ARM7ROMOffset,h.ARM7Size,length),"Truncated ARM binaries");
    require(uint64_t(h.ARM9ROMOffset)+h.ARM9Size<=h.ARM7ROMOffset ||
        uint64_t(h.ARM7ROMOffset)+h.ARM7Size<=h.ARM9ROMOffset,"Overlapping ARM binaries");
    require(!(h.ARM9ROMOffset%4 || h.ARM7ROMOffset%4 || h.ARM9Size%4 || h.ARM7Size%4 ||
        h.ARM9RAMAddress%4 || h.ARM7RAMAddress%4),"Unaligned ARM boot span");
    require(h.ARM9ROMOffset<0x4000 || h.ARM9ROMOffset>=0x8000 || h.ARM9Size>=0x800,
        "Truncated secure area");
    require(h.ARM9EntryAddress<=0x023bfe00,"Unsupported frontend ARM9 entry");
    require(memory(h.ARM9EntryAddress,h.ARM9RAMAddress,h.ARM9Size,false) &&
        memory(h.ARM7EntryAddress,h.ARM7RAMAddress,h.ARM7Size,true),"Unsupported DS boot memory range");
    require(span(h.FNTOffset,h.FNTSize,length) && span(h.FATOffset,h.FATSize,length) &&
        span(h.ARM9OverlayOffset,h.ARM9OverlaySize,length) && span(h.ARM7OverlayOffset,h.ARM7OverlaySize,length) &&
        h.FATSize%8==0 && h.ARM9OverlaySize%32==0 && h.ARM7OverlaySize%32==0 &&
        (!h.BannerOffset || span(h.BannerOffset,0x840,length)) &&
        (!h.ROMSize || h.ROMSize<=length),"Truncated ROM metadata");
    for(u32 i=0;i<h.FATSize;i+=8) {
        auto start=le32(raw+h.FATOffset+i),end=le32(raw+h.FATOffset+i+4);
        require(start<=end && end<=length,"Invalid NitroFS file bounds");
    }
    require(!h.IsDSi() || (!(h.DSiCryptoFlags&2) && span(h.DSiARM9iROMOffset,h.DSiARM9iSize,length) &&
        span(h.DSiARM7iROMOffset,h.DSiARM7iSize,length)),"Unsupported encrypted/invalid DSi content");
    const bool home=h.IsHomebrew();
    require(home || (h.NintendoLogoCRC16==0xcf56 && crc16(raw+0xc0,0x9c)==0xcf56),"Unrecognized cartridge logo identity");
    require(!(h.GameTitle[0]==0 && !std::strncmp(h.GameTitle+1,"SD/TF-NDS",9) &&
        h.GameCodeAsU32()==0x414d5341),"Unsupported flashcart");
    if(!home) {
        ROMListEntry params{};
        require(!NDSCart::ReadROMParams(h.GameCodeAsU32(),&params) || params.SaveMemType<=7,
            "Unsupported cartridge NAND/save capacity");
        require(h.GameCode[0]!='I' && std::strncmp(h.GameCode,"UZP",3)!=0,"Unsupported special cartridge hardware");
    }
    u32 padded=paddedSize(length);
    require(NDSCart::ValidateROM(padded,h),"Upstream ROM validation failed");
    unsigned patches=0;
    if(home) {
        // Upstream scans ARM9 bytewise including a 12-byte lookahead. Reject
        // ambiguous multiple drivers and any reservation outside raw ARM9.
        const size_t end=size_t(h.ARM9ROMOffset)+h.ARM9Size;
        require(end+11<=padded,"ARM9 patch scan exceeds padded ROM");
        for(size_t i=h.ARM9ROMOffset;i<end;i++) {
            u8 tail[12]{};
            const u8* signature=raw+i;
            if(i+12>length) {
                std::memcpy(tail,raw+i,length-i);
                signature=tail;
            }
            if(std::memcmp(signature,melonDLDI,12))continue;
            require(++patches==1 && i%4==0 && i+128<=end,"Ambiguous or truncated DLDI header");
            const u8* p=raw+i;
            require(p[12]==1 && p[15]>=melonDLDI[13] && p[15]<=24 &&
                i+(size_t(1)<<p[15])<=end && i+sizeof(melonDLDI)<=end &&
                std::memchr(p+0x10,0,0x30),"Invalid DLDI reservation");
            u32 addr=le32(p+0x40);
            if(!addr)addr=le32(p+0x68)-0x80;
            require(addr==h.ARM9RAMAddress+(i-h.ARM9ROMOffset),"Invalid DLDI relocation base");
            // Scan the original reservation too: hidden second signatures
            // must not become ambiguous on a subsequent upstream reset.
        }
    }
    // Explicit proof follows a successful no-SD admission of these same
    // bytes. No need to construct a second cart before the detached patch.
    if(makeProof) {
        require(home && patches==1,"Explicit SD requires one valid DLDI reservation");
        require(((uint64_t(h.ARM9RAMAddress)+h.ARM9Size+15)&~uint64_t(15))+32<=0x02400000,"No room for DS SD boot arguments");
        auto [bytes,n]=PadToPowerOf2(std::move(owned),padded);
        auto detached=std::make_unique<Oracle>(std::move(bytes),n,0,ROMListEntry{},nullptr,std::nullopt);
        detached->patch();
        return {DldiCandidate,0,padded,std::move(detached)};
    }
    auto cart=NDSCart::ParseROM(std::move(owned),padded,nullptr,std::nullopt);
    require(bool(cart) && cart->GetROMLength()==padded,"Upstream rejected ROM");
    u32 sram=cart->GetSaveMemoryLength();
    require((home && cart->Type()==NDSCart::Homebrew && sram==0) ||
        (!home && cart->Type()==NDSCart::Retail && sram<=1024*1024),"Unsupported cartridge storage combination");
    return {home?(patches?DldiCandidate:PlainHomebrew):Cartridge,sram,padded,{}};
}
inline Result inspect(const u8* raw,size_t length,bool makeProof) {
    require(raw!=nullptr,"Missing ROM");
    auto bytes=std::make_unique<u8[]>(paddedSize(length));
    std::memcpy(bytes.get(),raw,length);
    return inspectOwned(std::move(bytes),length,makeProof);
}
}
