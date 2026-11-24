// SPDX-License-Identifier: GPL-3.0-or-later
// Bounded deterministic in-process mutation of licensed ROMs only.
// Links the actual adapter and upstream parser/patcher, not a duplicate.
#include "ds_runtime_proof.hpp"
#include <fstream>
#include <algorithm>
#include <iostream>
#include <random>
#include <filesystem>
using namespace plump::dsproof;
int main(int argc,char** argv) {
    if(argc<2)return 2;
    std::mt19937 rng(0xE4A2026);
    unsigned admitted=0,rejected=0,patched=0,proofRejected=0,cases=0;
    auto run=[&](const std::vector<u8>& bytes,bool proof) {
        ++cases;
        try {
            auto result=inspect(bytes.data(),bytes.size(),false);
            ++admitted;
            if(proof && result.mode==DldiCandidate) {
                try {
                    auto p=inspect(bytes.data(),bytes.size(),true);
                    if(!p.injected || p.padded!=result.padded)std::abort();
                    ++patched;
                }catch(const std::runtime_error&) {++proofRejected;}
            }
        }catch(const std::runtime_error&) {++rejected;}
    };
    for(int i=1;i<argc;i++) {
        std::ifstream f(argv[i],std::ios::binary);
        std::vector<u8> base((std::istreambuf_iterator<char>(f)),{});
        if(base.size()<4096 || base.size()>1024*1024)return 3;
        run(base,true);
        auto repair=[](std::vector<u8>& data) {
            auto crc=crc16(data.data(),0x15e);
            data[0x15e]=crc&255;data[0x15f]=crc>>8;
        };
        const u8 magic[]={0xed,0xa5,0x8d,0xbf,0x20,0x43,0x68,0x69,0x73,0x68,0x6d,0};
        auto driver=std::search(base.begin(),base.end(),std::begin(magic),std::end(magic));
        size_t d=driver-base.begin();
        for(int n=0;n<512;n++) {
            auto bytes=base;
            switch(n%4) {
                case 0: { // repaired CRC permits adversarial headers to reach actual parser
                    for(unsigned j=0;j<1+rng()%6;j++)bytes[rng()%0x240]^=1U<<(rng()%8);
                    repair(bytes);break;
                }
                case 1: {
                    const size_t fields[]={0x20,0x24,0x28,0x2c,0x30,0x34,0x38,0x3c,0x40,0x44,0x48,0x4c,0x50,0x54,0x58,0x5c,0x68,0x80,0x1c0,0x1cc,0x1d0,0x1dc};
                    size_t offset=fields[rng()%std::size(fields)];
                    u32 value=rng()%2?rng():static_cast<u32>(base.size()+int(rng()%64)-32);
                    for(unsigned j=0;j<4;j++)bytes[offset+j]=value>>(8*j);
                    repair(bytes);break;
                }
                case 2:
                    if(d+128<base.size()) {
                        for(unsigned j=0;j<1+rng()%6;j++)bytes[d+12+rng()%116]^=1U<<(rng()%8);
                    }else bytes[0x200+rng()%(base.size()-0x200)]^=1;
                    break;
                case 3:
                    bytes.resize(rng()%base.size());break;
            }
            run(bytes,true);
        }
    }
    std::cout<<"MUTATION cases="<<cases<<" admitted="<<admitted<<" rejected="<<rejected<<" patched="<<patched<<" proofRejected="<<proofRejected<<" seed=0xE4A2026\n";
    return cases==admitted+rejected?0:4;
}
