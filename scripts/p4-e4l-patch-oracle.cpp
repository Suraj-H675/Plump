// SPDX-License-Identifier: GPL-3.0-or-later
// Host-only oracle: call the pinned melonDS binary patch and padding
// methods on an independently owned ROM buffer, without opening any FAT image.
#include "NDSCart/CartSD.h"
#include "NDSCart/melonDLDI.h"
#include "Utils.h"
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <vector>
using namespace melonDS;
class Oracle final : public NDSCart::CartSD {
public:
    using CartSD::CartSD;
    void patch() { ApplyDLDIPatch(melonDLDI,sizeof(melonDLDI),false); }
};
static u32 le32(const std::vector<u8>& data,size_t off) {
    return u32(data.at(off)) | u32(data.at(off+1))<<8 |
           u32(data.at(off+2))<<16 | u32(data.at(off+3))<<24;
}
int main(int argc,char** argv) {
    try {
        if(argc!=3) throw std::runtime_error("ROM EXPECTED_OUTPUT");
        namespace fs=std::filesystem;
        fs::path input=argv[1],output=argv[2];
        if(!fs::is_regular_file(fs::symlink_status(input)) ||
                fs::exists(fs::symlink_status(output)) ||
                fs::file_size(input)<4096 || fs::file_size(input)>64*1024*1024)
            throw std::runtime_error("Unbounded input or existing output");
        std::ifstream in(input,std::ios::binary);
        std::vector<u8> bytes((std::istreambuf_iterator<char>(in)),{});
        if(bytes.size()!=fs::file_size(input))throw std::runtime_error("Input changed");
        const size_t offset=le32(bytes,0x20),size=le32(bytes,0x2c);
        size_t paddedSize=1;
        while(paddedSize<bytes.size())paddedSize*=2;
        // Pinned upstream reads a 12-byte signature at each ARM9 byte.
        if(offset<0x200 || size<12 || offset+size>bytes.size() ||
                offset+size+11>paddedSize || (bytes[18]&3)==3 ||
                !(offset<0x4000 || !std::memcmp(bytes.data()+12,"####",4)))
            throw std::runtime_error("Unsupported DS homebrew header");
        // Match upstream byte-for-byte scan, including lookahead into padding.
        std::vector<u8> scan(bytes);
        scan.resize(paddedSize,0);
        unsigned patches=0;
        for(size_t i=offset;i<offset+size;i++) {
            if(std::memcmp(scan.data()+i,melonDLDI,12))continue;
            if(i+128>offset+size || bytes[i+0x0f]<melonDLDI[0x0d] ||
                bytes[i+0x0f]>24 || i+(size_t(1)<<bytes[i+0x0f])>offset+size ||
                i+sizeof(melonDLDI)>offset+size ||
                !std::memchr(bytes.data()+i+0x10,0,0x30))
                throw std::runtime_error("Unbounded or undersized DLDI reservation");
            ++patches;
            i+=sizeof(melonDLDI)-1;
        }
        auto [padded,n]=PadToPowerOf2(bytes.data(),bytes.size());
        Oracle cart(std::move(padded),n,0,{},nullptr,std::nullopt);
        cart.patch();
        std::ofstream out(output,std::ios::binary);
        out.write(reinterpret_cast<const char*>(cart.GetROM()),cart.GetROMLength());
        out.close();
        if(!out)throw std::runtime_error("Oracle output failed");
        std::cout<<"ORACLE padded="<<n<<" patches="<<patches<<"\n";
        return 0;
    }catch(const std::exception& e){std::cerr<<e.what()<<"\n";return 2;}
}
