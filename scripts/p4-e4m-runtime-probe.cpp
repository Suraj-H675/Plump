// SPDX-License-Identifier: GPL-3.0-or-later
#include "ds_runtime_proof.hpp"
#include <fstream>
#include <iostream>
#include <filesystem>
int main(int argc,char** argv) {
    try {
        if(argc!=2 && argc!=3)throw std::runtime_error("ROM [FRESH_PATCHED_OUTPUT]");
        namespace fs=std::filesystem;
        if(!fs::is_regular_file(fs::symlink_status(argv[1])) || fs::file_size(argv[1])>64*1024*1024 ||
            (argc==3 && fs::exists(fs::symlink_status(argv[2]))))throw std::runtime_error("Unbounded input or existing output");
        std::ifstream in(argv[1],std::ios::binary);
        std::vector<melonDS::u8> bytes((std::istreambuf_iterator<char>(in)),{});
        auto r=plump::dsproof::inspect(bytes.data(),bytes.size(),argc==3);
        if(argc==3) {
            std::ofstream out(argv[2],std::ios::binary);
            out.write(reinterpret_cast<const char*>(r.injected.data()),r.injected.size());
            out.close();if(!out)throw std::runtime_error("Proof output failed");
        }
        std::cout<<"ADMITTED mode="<<r.mode<<" sram="<<r.sram<<" padded="<<r.padded<<"\n";
        return 0;
    }catch(const std::exception& e){std::cerr<<"REJECTED "<<e.what()<<"\n";return 2;}
}
