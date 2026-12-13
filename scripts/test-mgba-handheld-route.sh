#!/usr/bin/env bash
# Linux host/JNI proof. The actual Android surface/device is tested separately.
set -euo pipefail
root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
work="$(mktemp -d "${TMPDIR:-/tmp}/plump-handheld-route.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
source "$root/scripts/pinned-source.sh"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
source_dir="${PLUMP_MGBA_TEST_SOURCE:-$root/app/build/upstream/mgba-source}"
include="${PLUMP_MGBA_INCLUDE:-$source_dir/include}"
core="${PLUMP_MGBA_HOST_CORE:-}"
java="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
cmake="${PLUMP_CMAKE:-$sdk/cmake/3.22.1/bin/cmake}"
"$cmake" "-DPLUMP_MGBA_INCLUDE=$include" -P "$root/app/src/main/cpp/verify_mgba_rom_headers.cmake"
# Exercise both real adapter drains with synthetic input and forced allocation refusal.
# The fixture uses a small JNI table and no Android/audio device or loaded core.
for adapter in mgba ds; do
  extra=()
  if [[ "$adapter" == ds ]]; then extra+=(-DPLUMP_TEST_DS_PCM); fi
  "${CXX:-g++}" -std=c++17 -O2 -Wall -Wextra -Werror -isystem "$include" \
    -I"$root/tests/native/android-host-stubs" -I"$root/app/src/main/cpp" -I"$java/include" \
    -I"$java/include/linux" "$root/tests/native/pcm_drain_test.cpp" "${extra[@]}" \
    -Wl,--wrap=_Znwm -ldl -pthread -o "$work/pcm-$adapter"
  "$work/pcm-$adapter"
done
if [[ -z "$core" ]]; then
  # Use the pinned source prepared by the Android build, never the Android .so.
  # Keep the native test build private and disposable; do not fetch anything here.
  plump_verify_checkout 'mGBA host test source' "$source_dir" "$plump_pinned_mgba"
  ninja="${PLUMP_NINJA:-$sdk/cmake/3.22.1/bin/ninja}"
  "$cmake" -S "$source_dir" -B "$work/host" -G Ninja -DCMAKE_MAKE_PROGRAM="$ninja" \
    -DCMAKE_BUILD_TYPE=Release -DBUILD_LIBRETRO=ON -DSKIP_LIBRARY=ON \
    -DDISABLE_DEPS=ON -DBUILD_SDL=OFF -DBUILD_QT=OFF -DBUILD_TEST=OFF \
    -DBUILD_SUITE=OFF -DBUILD_CINEMA=OFF -DBUILD_GL=OFF -DBUILD_GLES2=OFF \
    -DBUILD_GLES3=OFF -DBUILD_PERF=OFF -DBUILD_PYTHON=OFF -DBUILD_EXAMPLE=OFF
  "$cmake" --build "$work/host" --target mgba_libretro --parallel "${PLUMP_HOST_JOBS:-2}"
  core="$work/host/mgba_libretro.so"
fi
test -f "$core" || { echo 'Linux mGBA host core is missing.' >&2; exit 1; }
ln -s "$(realpath -- "$core")" "$work/libmgba_libretro.so"
python3 "$root/tests/roms/make-gbx-route-fixtures.py" "$work/roms"
"${CXX:-g++}" -std=c++17 -O2 -Wall -Wextra -Werror -isystem "$include" \
  -I"$root/tests/native/android-host-stubs" -I"$root/app/src/main/cpp" -I"$java/include" \
  -I"$java/include/linux" "$root/tests/native/mgba_handheld_route_test.cpp" \
  -L"$java/lib/server" -Wl,-rpath,"$java/lib/server" -Wl,--export-dynamic,--wrap=_Znwm,--wrap=_ZdlPv,--wrap=_ZdlPvm -ldl -pthread -ljvm -o "$work/test"
LD_LIBRARY_PATH="$work${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" "$work/test" "$work/roms"
