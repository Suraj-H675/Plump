#!/usr/bin/env bash
# Linux host/JNI proof. The actual Android surface/device is tested separately.
set -euo pipefail
root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
work="$(mktemp -d "${TMPDIR:-/tmp}/plump-handheld-route.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
core="${PLUMP_MGBA_HOST_CORE:-$root/app/build/p4-a-work/mgba-host/mgba_libretro.so}"
include="${PLUMP_MGBA_INCLUDE:-$root/app/build/upstream/mgba-source/include}"
java="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
cmake="${PLUMP_CMAKE:-${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}/cmake/3.22.1/bin/cmake}"
test -f "$core" || { echo 'Build the pinned Linux mGBA host core first.' >&2; exit 1; }
"$cmake" "-DPLUMP_MGBA_INCLUDE=$include" -P "$root/app/src/main/cpp/verify_mgba_rom_headers.cmake"
ln -s "$(realpath -- "$core")" "$work/libmgba_libretro.so"
python3 "$root/tests/roms/make-gbx-route-fixtures.py" "$work/roms"
"${CXX:-g++}" -std=c++17 -O2 -Wall -Wextra -Werror -isystem "$include" \
  -I"$root/tests/native/android-host-stubs" -I"$root/app/src/main/cpp" -I"$java/include" \
  -I"$java/include/linux" "$root/tests/native/mgba_handheld_route_test.cpp" \
  -L"$java/lib/server" -Wl,-rpath,"$java/lib/server" -Wl,--export-dynamic -ldl -pthread -ljvm -o "$work/test"
LD_LIBRARY_PATH="$work${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" "$work/test" "$work/roms"
