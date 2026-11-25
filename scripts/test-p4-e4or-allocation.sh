#!/usr/bin/env bash
# Reproduce the bounded, real-core allocation failure matrix in fresh owned paths.
# Run after building the exact pinned host core and preparing the E4M/E4N licensed
# fixtures. Existing-stage cases additionally need the verified E4OR host history.
set -euo pipefail
cd "$(dirname "$0")/.."
b="$PWD/app/build/p4-e4or"
tag="${1:-recheck}"
[[ "$tag" =~ ^[a-zA-Z0-9-]+$ ]]
lib="$b/alloc-fault-$tag.so"
test ! -e "$lib"
g++ -std=c++17 -O2 -shared -fPIC scripts/p4-e4or-alloc-fault.cpp -ldl -o "$lib"
while read -r label route phase site nth policy image; do
    [[ -n "$label" ]]
    log="$b/matrix-$tag-$label.log"
    test ! -e "$log"
    LD_PRELOAD="$lib" timeout 90s python3 tests/roms/verify-p4-e4or-allocation.py \
        "$tag-$label" "$route" "$phase" "$site" "$nth" "$policy" "$image" > "$log" 2>&1
    grep 'PASS_ALLOCATION_RECOVERY' "$log"
done <<'CASES'
init-mutex cart init Mutex_Create 1 once fresh
init-queue cart init registerInstance 1 once fresh
options cart load RegisterCoreOptions 1 once fresh
dirent cart load dirent_treeC 1 once fresh
path cart load get_save_path 1 once fresh
pixel cart load PixelBufferC 1 once fresh
gpu cart load GPU11SetRenderer 1 once fresh
framebuffer cart load SoftRendererC 4 once fresh
render3d cart load SoftRendererC 7 once fresh
sema cart load Semaphore_Create 3 once fresh
spi cart load SPIHostC 3 once fresh
spu cart load Mutex_Create 1 once fresh
task cart load TaskSpecC 2 once fresh
task-persistent cart load TaskSpecC 2 persistent fresh
sd-open sd load @Platform8OpenFile 1 once fresh
sd-index sd load @FATStorage4Load 1 once fresh
sd-inject sd load FATStorage10InjectFile 1 once fresh
sd-sema sd load Semaphore_Create 3 once fresh
sd-task sd load TaskSpecC 2 once fresh
sd-persistent sd load FATStorage10InjectFile 1 persistent fresh
blip-second cart load C:blip_new 2 once fresh
audio-output cart load C:SPU10InitOutput 1 once fresh
sd-blip-second sd load C:blip_new 2 once fresh
sd-audio-output sd load C:SPU10InitOutput 1 once fresh
init-persistent cart init registerInstance 1 persistent fresh
existing-inject sd load FATStorage10InjectFile 1 once existing
existing-sema sd load Semaphore_Create 3 once existing
CASES
