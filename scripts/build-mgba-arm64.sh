#!/usr/bin/env bash
set -euo pipefail

# No core source or generated emulator binary is tracked by Plump.
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$root/scripts/pinned-source.sh"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
ndk="${ANDROID_NDK_ROOT:-$sdk/ndk/$plump_pinned_ndk}"
sha=d58ea8a86f30598fbf3958585de3d33028535072
source_dir="${PLUMP_MGBA_SOURCE:-${XDG_CACHE_HOME:-$HOME/.cache}/plump/upstream/mgba}"
# Do not retarget an older CMake cache which points at the donor's checkout.
output="$root/app/build/upstream/mgba-repro-arm64"
build_source="$root/app/build/upstream/mgba-source"
sdk_tools="$sdk/cmake/3.22.1/bin"

plump_verify_android_ndk "$ndk"
if [[ ! -x "$sdk_tools/cmake" || ! -x "$sdk_tools/ninja" ]]; then
  printf 'Install Android SDK CMake 3.22.1 (with Ninja) under %s.\n' "$sdk" >&2
  exit 1
fi
export LC_ALL=C TZ=UTC

if [[ -n "${PLUMP_MGBA_SOURCE:-}" ]]; then
  plump_verify_checkout mGBA "$source_dir" "$sha"
else
  plump_prepare_checkout mGBA "$source_dir" "$sha" https://github.com/mgba-emu/mgba.git src include res
fi
plump_prepare_mgba_build_source "$source_dir" "$build_source" "$sha"
SOURCE_DATE_EPOCH=$(git -C "$build_source" show -s --format=%ct "$sha")
export SOURCE_DATE_EPOCH

# Keep scratch compilation output off /tmp, which may have a user quota.
mkdir -p "$output/tmp"
export TMPDIR="$output/tmp"
"$sdk_tools/cmake" -S "$build_source" -B "$output" -G Ninja \
  -DCMAKE_MAKE_PROGRAM="$sdk_tools/ninja" \
  -DCMAKE_PROJECT_mGBA_INCLUDE="$root/scripts/mgba-reproducible.cmake" \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_LIBRETRO=ON -DSKIP_LIBRARY=ON \
  -DDISABLE_DEPS=ON -DBUILD_SDL=OFF -DBUILD_QT=OFF \
  -DBUILD_TEST=OFF -DBUILD_SUITE=OFF -DBUILD_CINEMA=OFF \
  -DBUILD_GL=OFF -DBUILD_GLES2=OFF -DBUILD_GLES3=OFF \
  -DBUILD_PERF=OFF -DBUILD_PYTHON=OFF -DBUILD_EXAMPLE=OFF
"$sdk_tools/cmake" --build "$output" --target mgba_libretro --parallel 4

# A repeatable new binary is not automatically the accepted binary. Compare
# the pre-strip input pin, not the different Gradle-packaged checkpoint pin.
plump_verify_mgba_build_input "$output/mgba_libretro.so" \
  "$root/app/src/main/java/dev/plump/emulator/PinnedCheckpointIdentity.java"
destination="$root/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$destination"
install -m 0644 "$output/mgba_libretro.so" "$destination/libmgba_libretro.so"
echo "Built mGBA $sha for Android arm64-v8a (API 26)"
sha256sum "$destination/libmgba_libretro.so"
