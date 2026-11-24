#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
b="$PWD/app/build/p4-e4n"
d="$PWD/app/build/p4-e4f-candidate"
src="$d/host-deps/melonds-src/src"
core="$d/host-build-isolated/src/libretro/melondsds_libretro.so"
echo '55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d  '"$core" | sha256sum -c
mkdir -p "$b/sanitizer"
# Upstream bytewise DLDI search uses unaligned u32 reads on target architectures.
# Alignment is independently audited; do not suppress address or other UBSan checks.
flags=(-std=gnu++17 -O1 -g -fPIC -fno-omit-frame-pointer -fsanitize=address,undefined -fno-sanitize=alignment -fno-sanitize-recover=all -DARCHITECTURE_x86_64=1 -DHAVE_ZLIB -DHAVE_THREADS -DHAVE_MMAP -DHAVE_NETWORKING -DHAVE_NETWORKING_DIRECT_MODE -DMELONDS_GL_HEADER='"PlatformOGLPrivate.h"' -DPLUMP_E4F_SKIP_IDENTICAL_HOMEBREW_INJECTION=1 -I"$src" -I"$d/host-deps/melonds-build/src" -I"$src/teakra/include")
for unit in NDSCart.cpp Utils.cpp NDSCart/CartSD.cpp NDSCart/CartCommon.cpp NDSCart/CartHomebrew.cpp NDSCart/CartRetail.cpp; do
    g++ "${flags[@]}" -c "$src/$unit" -o "$b/sanitizer/${unit##*/}.o"
done
g++ "${flags[@]}" -Iapp/src/main/cpp scripts/p4-e4n-mutation-probe.cpp "$b"/sanitizer/{NDSCart,Utils,CartSD,CartCommon,CartHomebrew,CartRetail}.cpp.o "$core" -Wl,-rpath,"$(dirname "$core")" -Wl,--export-dynamic -no-pie -o "$b/sanitizer/mutation"
ASAN_OPTIONS=detect_leaks=0:halt_on_error=1 UBSAN_OPTIONS=halt_on_error=1 "$b/sanitizer/mutation" app/build/p4-e4m/roms/*/*.nds app/build/p4-e4l/multifile/*.nds app/build/p4-e4l/nitrofs/*.nds app/build/p4-e4n/roms/nested/*.nds >"$b/sanitizer/mutation.log" 2>&1
tail -1 "$b/sanitizer/mutation.log"
