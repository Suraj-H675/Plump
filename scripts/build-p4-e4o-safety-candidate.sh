#!/usr/bin/env bash
# Reproducible opt-in P4-E4O melonDS candidate, separate from all accepted cores.
# Builds a native Linux host library and an ARM64 Android library. Never installs.
set -euo pipefail
repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo"
old="$repo/app/build/p4-e3f-close-core"
out="$repo/app/build/p4-e4o/core"
ndk="${ANDROID_NDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/28.2.13676358}"
original_core=abedb9ee7c1fcdc91a6b4451d3fba7fc9679f922e8b665c745e07a589eab27ad
original_fat=8c6eeabd1bf6303d6578789aae2a24e7f6ee7a859adb0a127c7c4f293c9ba65e
patched_fat=74ce6b2e0dab2838478b15eae8d300e855d59a9508f803a9e54db3d7469d414b
patchfile="$repo/patches/p4-e4f/melonds-skip-identical-homebrew-rom.patch"
old_production="$(sha256sum app/src/main/jniLibs/arm64-v8a/libmelondsds_libretro.so | cut -d' ' -f1)"
test "$(sha256sum "$old/libmelondsds_libretro.so" | cut -d' ' -f1)" = "$original_core"
test "$(sha256sum "$old/deps/melonds-src/src/FATStorage.cpp" | cut -d' ' -f1)" = "$original_fat"
test "$(git -C "$old/deps/melonds-src" rev-parse HEAD)" = 16f127dbb587a73371827ce79689c5d237c4b59b
test -x "$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"

# All inputs come from the already pinned accepted E3F local source snapshot.
# No upstream fetch, no editing the prior source, no newly downloaded content.
pins=(
  'melonds 16f127dbb587a73371827ce79689c5d237c4b59b'
  'libretro-common fa8a1b572a444fcb552007019f8caf68281108aa'
  'embed-binaries 078b62beba97e8192c99bfb16d5e17220cfc7598'
  'glm 6f14f4792a0cde5d0cf2c910506724d61cb95834'
  'libslirp e61dbd459c8c06607b3a84694489427e8ec60f17'
  'pntr a47fe167703b0ac3bfad00785b20b0dce6712509'
  'fmt 1be298e1bd68957e4cd352e1f676f00e07dcfb57'
  'yamc 4e015a7e8eb0d61c34e6928676c8c78881a72d73'
  'span-lite f63fe2974943b5f555b928b10d910e457fbb93d4'
  'date 179a6b921ccd6179d5b04dce812a89f71a51b4df'
  'zlib da607da739fa6047df13e66a2af6b8bec7c2a498'
)
if [[ ! -e "$out/frontend" ]]; then
  test ! -e "$out/deps/melonds-src"
  mkdir -p "$out/deps" "$out/tmp"
  cp -a --reflink=auto "$old/frontend" "$out/frontend"
  for item in "${pins[@]}"; do
    read -r name revision <<< "$item"
    test -d "$old/deps/$name-src"
    cp -a --reflink=auto "$old/deps/$name-src" "$out/deps/$name-src"
  done
fi
test -d "$out/frontend" && test -d "$out/deps/melonds-src"
# Apply exact safety patches once, in the new source trees.
if [[ ! -f "$out/safety-patched" ]]; then
  patch --batch --forward -d "$out/deps/melonds-src" -p1 < "$repo/patches/p4-e4o/melonds-safety.patch"
  patch --batch --forward -d "$out/frontend" -p1 < "$repo/patches/p4-e4o/frontend-safety.patch"
  touch "$out/safety-patched"
fi
target="$out/deps/melonds-src/src/FATStorage.cpp"
actual="$(sha256sum "$target" | cut -d' ' -f1)"
if [[ "$actual" == "$original_fat" ]]; then
  patch --batch --forward -d "$out/deps/melonds-src" -p1 < "$patchfile"
else
  test "$actual" = "$patched_fat"
fi
test "$(sha256sum "$target" | cut -d' ' -f1)" = "$patched_fat"
test "$(sha256sum "$old/deps/melonds-src/src/FATStorage.cpp" | cut -d' ' -f1)" = "$original_fat"

# CMake FetchContent uses one shared *-build directory per BASE_DIR, not per
# top-level CMake build. Reusing it across Linux and Android contaminates
# cross-compiled dependency objects and makes the host output unstable.
# Keep pinned source revisions identical but give every ABI its own isolated
# dependency build tree. This is NOT a second source modification pipeline.
host_deps="$out/host-deps"
if [[ ! -d "$host_deps/melonds-src" ]]; then
  test ! -e "$host_deps"
  mkdir -p "$host_deps"
  for item in "${pins[@]}"; do
    read -r name revision <<< "$item"
    cp -a --reflink=auto "$out/deps/$name-src" "$host_deps/$name-src"
  done
fi
test "$(sha256sum "$host_deps/melonds-src/src/FATStorage.cpp" | cut -d' ' -f1)" = "$patched_fat"
test "$(git -C "$host_deps/melonds-src" rev-parse HEAD)" = 16f127dbb587a73371827ce79689c5d237c4b59b

args=()
for item in "${pins[@]}"; do
  read -r name revision <<< "$item"
  variable="$(printf '%s' "$name" | tr '[:lower:]-' '[:upper:]_')"
  args+=("-D${variable}_REPOSITORY_TAG=$revision")
done
export TMPDIR="$out/tmp"
mkdir -p "$TMPDIR"
common=(
  -G Ninja -DCMAKE_BUILD_TYPE=Release
  -DENABLE_OPENGL=OFF -DENABLE_JIT=OFF -DENABLE_COMPUTE_RENDERER=OFF
  -DENABLE_THREADED_RENDERER=OFF -DENABLE_NETWORKING=ON
  -DBUILD_TESTING=OFF -DFETCHCONTENT_FULLY_DISCONNECTED=ON
  "-DFETCHCONTENT_BASE_DIR=$out/deps"
  "-DCMAKE_CXX_FLAGS=-DPLUMP_E4F_SKIP_IDENTICAL_HOMEBREW_INJECTION=1"
)

if [[ "${PLUMP_E4O_HOST_ONLY:-1}" != 1 ]]; then
  cmake -S "$out/frontend" -B "$out/android-build" "${common[@]}" \
    "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 "${args[@]}"
  cmake --build "$out/android-build" --parallel "${PLUMP_E4O_JOBS:-2}"
  android="$out/android-build/src/libretro/melondsds_libretro_android.so"
  test -s "$android"
  "$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-unneeded \
    -o "$out/libmelondsds_libretro_e4o.so" "$android"
  "$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -h \
    "$out/libmelondsds_libretro_e4o.so" | grep 'Machine:.*AArch64' >/dev/null
  for symbol in melondsds_dldi_status_v1 melondsds_dldi_close_v1; do
    "$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm" -D \
      "$out/libmelondsds_libretro_e4o.so" | grep " $symbol$" >/dev/null
  done
  mkdir -p "$out/proof-link"
  cp "$out/libmelondsds_libretro_e4o.so" "$out/proof-link/libmelondsds_libretro.so"
  sha256sum "$out/libmelondsds_libretro_e4o.so" | tee "$out/android-core.sha256"
fi

host_build="$out/host-build-isolated"
if [[ -f "$host_build/CMakeCache.txt" ]]; then
  # A redundant configure of this pinned frontend regenerates dependency
  # headers/archive inputs, resulting in a different ELF build-id even with
  # unchanged source. Reuse the already verified cache and let Ninja rebuild
  # only actual changed dependencies. A changed toolchain needs a separately
  # identified candidate build, not a silent overwrite.
  grep -Fqx "FETCHCONTENT_BASE_DIR:PATH=$host_deps" "$host_build/CMakeCache.txt"
  grep -Fqx 'CMAKE_CXX_FLAGS:STRING=-DPLUMP_E4F_SKIP_IDENTICAL_HOMEBREW_INJECTION=1' \
    "$host_build/CMakeCache.txt"
  grep -Fqx "CMAKE_HOME_DIRECTORY:INTERNAL=$out/frontend" "$host_build/CMakeCache.txt"
else
  cmake -S "$out/frontend" -B "$host_build" "${common[@]}" \
    "-DFETCHCONTENT_BASE_DIR=$host_deps" "${args[@]}"
fi
cmake --build "$host_build" --parallel "${PLUMP_E4O_JOBS:-2}"
host="$out/host-build-isolated/src/libretro/melondsds_libretro.so"
test -s "$host"
for symbol in melondsds_dldi_status_v1 melondsds_dldi_close_v1; do
  nm -D "$host" | grep " $symbol$" >/dev/null
done
sha256sum "$host" | tee "$out/host-core.sha256"

test "$(sha256sum "$old/libmelondsds_libretro.so" | cut -d' ' -f1)" = "$original_core"
test "$(sha256sum app/src/main/jniLibs/arm64-v8a/libmelondsds_libretro.so | cut -d' ' -f1)" = "$old_production"
echo "PASS_E4O_NATIVE_CANDIDATE_SEPARATE_PINNED_CORE_AND_PRODUCTION_UNCHANGED"
