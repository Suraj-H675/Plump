#!/usr/bin/env bash
# Fail closed under genuine E3F DLDI write, flush and native file-close faults.
# This never touches installed Android applications or any accepted binary.
set -euo pipefail
repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo"
core="$repo/app/build/p4-e4f-candidate/host-build-isolated/src/libretro/melondsds_libretro.so"
rom="$repo/app/build/p4-e1-b/rom-alpha/plump_e1b_alpha.nds"
baseline="$repo/app/build/p4-e3a/baseline/dldi_sd_card.bin"
expected=14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e
test "$(sha256sum "$core" | cut -d' ' -f1)" = 55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d
test "$(sha256sum "$rom" | cut -d' ' -f1)" = 1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588
test "$(sha256sum "$baseline" | cut -d' ' -f1)" = "$expected"
test "$(stat -c '%s' "$baseline")" -eq 134217728
classes="app/build/intermediates/javac/productionDebug/compileProductionDebugJavaWithJavac/classes:app/build/intermediates/javac/productionDebugUnitTest/compileProductionDebugUnitTestJavaWithJavac/classes"
test -f "app/build/intermediates/javac/productionDebugUnitTest/compileProductionDebugUnitTestJavaWithJavac/classes/dev/plump/emulator/VirtualSdRealCoreProbe.class"
out="$repo/app/build/p4-e4f-candidate/native-failure-runs"
test ! -L "$out"
mkdir -p "$out"
export PLUMP_E2_REAL_BASELINE_IMAGE="$baseline"
export PLUMP_E2_PYTHON=app/build/p4-e1-b/fat-inspector-venv/bin/python
for name in PLUMP_E2_FAIL_NEXT_DLDI_WRITE PLUMP_E2_FAIL_STREAM_FLUSH PLUMP_E2_FAIL_FILE_CLOSE; do
    root="$(mktemp -d "$out/$name-XXXXXXXX")"
    set +e
    env "$name=1" timeout 95 java -cp "$classes" \
        dev.plump.emulator.VirtualSdRealCoreProbe "$core" "$rom" "$root" \
        > "$root/result.log" 2>&1
    rc=$?
    set -e
    if (( rc == 0 || rc == 124 )); then
        echo "FAIL_E4F_UNEXPECTED_NATIVE_FAILURE_DISPOSITION name=$name rc=$rc" >&2
        tail -20 "$root/result.log" >&2
        exit 1
    fi
    test -f "$root/canonical/HEAD.1"
    test ! -e "$root/canonical/HEAD.0"
    grep -qx 'sequence=1' "$root/canonical/HEAD.1"
    test "$(find "$root/canonical/generations" -mindepth 1 -maxdepth 1 -type d | wc -l)" -eq 1
    test "$(find "$root/canonical/working" -mindepth 1 -maxdepth 1 -type d | wc -l)" -ge 1
    image="$(find "$root/canonical/generations" -type f -name dldi_sd_card.bin | head -1)"
    test -n "$image"
    test "$(sha256sum "$image" | cut -d' ' -f1)" = "$expected"
    test "$(sha256sum "$baseline" | cut -d' ' -f1)" = "$expected"
    fsck.fat -nv "$image" > "$root/verified-source-fsck.log"
    echo "PASS_E4F_REAL_NATIVE_FAIL_CLOSED $name process_rc=$rc original_head_sha256=$expected"
done
echo "PASS_E4F_REAL_NATIVE_WRITE_FLUSH_CLOSE_FAILURE_MATRIX"
