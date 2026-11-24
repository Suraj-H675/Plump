#!/usr/bin/env bash
# Host-only E4H acceptance: real pinned core, no guest frames during injection.
# All outputs are fresh ignored directories; the pinned seed is read-only input.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
core="$PWD/app/build/p4-e4f-candidate/host-build-isolated/src/libretro/melondsds_libretro.so"
seed="$PWD/app/build/p4-e3a/baseline/dldi_sd_card.bin"
rom="$PWD/app/build/p3-input-diagnostic/p3_input_diagnostic.nds"
export PLUMP_HOST_CORE="$core"
export PLUMP_HOST_CORE_SHA256=55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d
seed_sha=14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e
test "$(sha256sum "$core" | cut -d' ' -f1)" = "$PLUMP_HOST_CORE_SHA256"
test "$(sha256sum "$seed" | cut -d' ' -f1)" = "$seed_sha"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
classes="app/build/intermediates/javac/e4provisionDebug/compileE4provisionDebugJavaWithJavac/classes:app/build/intermediates/javac/e4provisionDebugUnitTest/compileE4provisionDebugUnitTestJavaWithJavac/classes:$sdk/platforms/android-35/android.jar"
test -f "${classes%%:*}/dev/plump/emulator/E4HProvisioning.class"
test -f "$sdk/platforms/android-35/android.jar"
base="$PWD/app/build/p4-e4h-host"
test ! -L "$base"
mkdir -p "$base"
out="$(mktemp -d "$base/acceptance-XXXXXXXX")"
echo "E4H_HOST_RUN=$out"
prepare() {
    mkdir -p "$1/save/melonDS DS" "$1/system"
    cp --sparse=always "$seed" "$1/save/melonDS DS/dldi_sd_card.bin"
    chmod u+w "$1/save/melonDS DS/dldi_sd_card.bin"
}
for fixture in cc0-input plump-alpha plump-beta; do
    run="$out/$fixture"
    prepare "$run"
    timeout 75 python3 tests/roms/verify-p4-e1-virtual-sd.py "$run" "$fixture" 0 provision-only > "$run/provision.log" 2>&1
    python3 - "$run/result.json" <<'PY'
import json, sys
r=json.load(open(sys.argv[1])); s=r["dldi_status_after_close"]
assert r["frames_rendered"]==s["dldi_read_calls"]==s["dldi_write_calls"]==0
assert s["version"]==1 and s["state"]==4 and s["image_bytes"]==134217728
assert s["sectors_written"]==(260 if r["case"]=="cc0-input" else 516)
assert all(s[k]==0 for k in ("first_error","last_error","last_fat_result","read_failures","write_failures","dldi_read_failures","dldi_write_failures","folder_sync","read_only"))
assert r["dldi_close_returned"] and all(s[k]==1 for k in ("dirty","flush_attempted","flush_succeeded","close_attempted","close_succeeded"))
assert r["image_sha256_before"]!=r["image_sha256_after"]
print("REAL_ZERO_FRAME_PROVISION",r["case"],s["sectors_written"],r["image_sha256_after"])
PY
    fsck.fat -n "$run/save/melonDS DS/dldi_sd_card.bin" > "$run/fsck.log"
done
for fault in PLUMP_E2_FAIL_STREAM_FLUSH PLUMP_E2_FAIL_FILE_CLOSE; do
    run="$out/$fault"
    prepare "$run"
    env "$fault=1" timeout 75 python3 tests/roms/verify-p4-e1-virtual-sd.py "$run" cc0-input 0 provision-only > "$run/provision.log" 2>&1
    python3 - "$run/result.json" "$fault" <<'PY'
import json,sys
r=json.load(open(sys.argv[1]));s=r["dldi_status_after_close"]
assert r["frames_rendered"]==s["dldi_read_calls"]==s["dldi_write_calls"]==0
assert not r["dldi_close_returned"]
assert s["first_error"] or s["last_error"] or not s["close_succeeded"]
print("REAL_ZERO_FRAME_PROVISION_FAILURE",sys.argv[2],s)
PY
done
java -cp "$classes" dev.plump.emulator.E4HProvisioningHostProbe "$out/transactions" "$seed" "$rom" "$out/cc0-input/save/melonDS DS/dldi_sd_card.bin" > "$out/transactions.log" 2>&1
grep -F PASS_E4H_HOST_TRANSACTION_PROBE "$out/transactions.log"
test "$(sha256sum "$seed" | cut -d' ' -f1)" = "$seed_sha"
echo PASS_P4_E4H_REAL_ZERO_FRAME_AND_TRANSACTION_MATRIX
