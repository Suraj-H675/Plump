#!/usr/bin/env bash
# Reproducible P3 software-renderer experiment. No BIOS, ROM, APK or device actions.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$root/scripts/pinned-source.sh"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
ndk="${ANDROID_NDK_ROOT:-$sdk/ndk/$plump_pinned_ndk}"
upstream="${PLUMP_MELONDS_DS_SOURCE:-${XDG_CACHE_HOME:-$HOME/.cache}/plump/upstream/melonds-ds}"
revision=f394adbacb5722ee97c1b37c8064da9a25818310
work="$root/app/build/p3-melonds-source"
build="$root/app/build/p3-melonds-repro-android"
deps="$root/app/build/p3-deps"
target="$root/app/src/main/jniLibs/arm64-v8a/libmelondsds_libretro.so"
sdk_tools="$sdk/cmake/3.22.1/bin"
dependencies=(melonds libretro-common embed-binaries glm libslirp pntr fmt yamc span-lite date zlib)

# A nonempty FetchContent override selects a different source directory than
# the verified <dep>-src checkout. Unlike the upstream REPOSITORY_TAG options,
# FetchContent uses the literal dependency name, including hyphens.
check_fetchcontent_cache() {
  local cache="$build/CMakeCache.txt" dep key value
  [[ -e "$cache" ]] || return 0
  for dep in "${dependencies[@]}"; do
    key="FETCHCONTENT_SOURCE_DIR_${dep^^}"
    value=$(sed -nE "s/^\"?${key}\"?:[^=]*=//p" "$cache") || return 1
    if [[ -n "${value%$'\r'}" ]]; then
      printf 'melonDS: %s overrides a pinned source in %s; preserve the cache and use a fresh build directory.\n' "$key" "$cache" >&2
      return 1
    fi
  done
}

plump_verify_android_ndk "$ndk"
check_fetchcontent_cache
if [[ ! -x "$sdk_tools/cmake" || ! -x "$sdk_tools/ninja" ]]; then
  printf 'Install Android SDK CMake 3.22.1 with Ninja.\n' >&2; exit 1
fi
export LC_ALL=C TZ=UTC ANDROID_NDK_ROOT="$ndk"
mkdir -p "$root/app/build/p3-tmp"
export TMPDIR="$root/app/build/p3-tmp"
if [[ -n "${PLUMP_MELONDS_DS_SOURCE:-}" ]]; then
  plump_verify_checkout 'melonDS DS adapter' "$upstream" "$revision"
else
  plump_prepare_checkout 'melonDS DS adapter' "$upstream" "$revision" https://github.com/JesseTG/melonds-ds.git
fi
SOURCE_DATE_EPOCH=$(git -C "$upstream" show -s --format=%ct "$revision")
export SOURCE_DATE_EPOCH
plump_export_checkout 'melonDS DS adapter' "$upstream" "$revision" "$work"

# Pin the actual fetched revisions, including melonDS, which upstream's CMake
# currently references by a mutable branch name. A build from a moving branch
# would not be a reproducible P3 test even when the Libretro wrapper is pinned.
revisions=(
  16f127dbb587a73371827ce79689c5d237c4b59b
  fa8a1b572a444fcb552007019f8caf68281108aa
  078b62beba97e8192c99bfb16d5e17220cfc7598
  6f14f4792a0cde5d0cf2c910506724d61cb95834
  e61dbd459c8c06607b3a84694489427e8ec60f17
  a47fe167703b0ac3bfad00785b20b0dce6712509
  1be298e1bd68957e4cd352e1f676f00e07dcfb57
  4e015a7e8eb0d61c34e6928676c8c78881a72d73
  f63fe2974943b5f555b928b10d910e457fbb93d4
  179a6b921ccd6179b5b04dce812a89f71a51b4df
  da607da739fa6047df13e66a2af6b8bec7c2a498
)
pins=()
for i in "${!dependencies[@]}"; do
  variable="$(printf '%s' "${dependencies[$i]}" | tr '[:lower:]-' '[:upper:]_')"
  pins+=("-D${variable}_REPOSITORY_TAG=${revisions[$i]}")
  checkout="$deps/${dependencies[$i]}-src"
  if [[ -e "$checkout" || -L "$checkout" ]]; then
    plump_verify_checkout "${dependencies[$i]}" "$checkout" "${revisions[$i]}"
  fi
done

"$sdk_tools/cmake" -S "$work" -B "$build" -G Ninja \
  -DCMAKE_MAKE_PROGRAM="$sdk_tools/ninja" \
  -DCMAKE_TOOLCHAIN_FILE="$root/scripts/melonds-android-toolchain.cmake" \
  "-DCMAKE_PROJECT_melonDS DS_INCLUDE=$root/scripts/melonds-reproducible.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 \
  -DCMAKE_BUILD_TYPE=Release -DENABLE_OPENGL=OFF -DENABLE_JIT=OFF \
  -DENABLE_COMPUTE_RENDERER=OFF -DENABLE_THREADED_RENDERER=OFF \
  -DENABLE_LTO_RELEASE=ON -DENABLE_LTO=OFF -DMELONDS_EMBED_BUILD_INFO=OFF \
  -DMELONDS_VERSION_SUFFIX= -DMELONDS_GIT_BRANCH= -DMELONDS_GIT_HASH= -DMELONDS_BUILD_PROVIDER= \
  -DENABLE_NETWORKING=ON -DBUILD_TESTING=OFF -DTRACY_ENABLE=OFF \
  -DFETCHCONTENT_BASE_DIR="$deps" "${pins[@]}"

check_fetchcontent_cache
for i in "${!dependencies[@]}"; do
  plump_verify_checkout "${dependencies[$i]}" "$deps/${dependencies[$i]}-src" "${revisions[$i]}"
done

# Upstream's no-networking configuration does not compile at this pinned
# revision because unrelated headers reference networking-only types.
# Compile upstream's supported codepath, but the frontend MUST force the
# emulated network mode to 'disabled' and request no Internet permission.
"$sdk_tools/cmake" --build "$build" --parallel "${PLUMP_DS_JOBS:-4}"
library="$build/src/libretro/melondsds_libretro_android.so"
test -s "$library"
candidate="$build/libmelondsds_libretro.jni.so"
"$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-unneeded -o "$candidate" "$library"
"$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -h "$candidate" | grep -q 'Machine:.*AArch64'
plump_publish_melonds_input "$candidate" \
  "$root/app/src/main/java/dev/plump/emulator/PinnedCheckpointIdentity.java" "$target"
sha256sum "$target"
echo 'Built the pinned Android ARM64 melonDS DS Libretro software core (GPLv3).'
