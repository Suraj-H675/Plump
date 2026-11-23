#!/usr/bin/env bash
# Genuine pinned melonDS host core; separate disposable FAT images only.
# Demonstrate that byte-identical homebrew reinjection is skipped WITHOUT
# changing DLDI mount/read semantics, FAT data, or the native close ABI.
set -euo pipefail
repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo"
candidate="$repo/app/build/p4-e4f-candidate/host-build-isolated/src/libretro/melondsds_libretro.so"
candidate_sha=55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d
control="$repo/app/build/p4-e2-work/melondsds_libretro_e2.so"
control_sha=3737f32e0c438a2dd5836abe1786c58ff02e93525239027c5d78b4c6b9df38c9
fixture="$repo/app/build/p3-input-diagnostic/p3_input_diagnostic.nds"
fixture_sha=109b7c302ade948e73b8b52081c37a380d8f1ea6a4c1be2cee062e1cd304482d
test "$(sha256sum "$candidate" | cut -d' ' -f1)" = "$candidate_sha"
test "$(sha256sum "$control" | cut -d' ' -f1)" = "$control_sha"
test "$(sha256sum "$fixture" | cut -d' ' -f1)" = "$fixture_sha"
test -x /usr/sbin/mkfs.fat || command -v mkfs.fat >/dev/null
test -x /usr/sbin/fsck.fat || command -v fsck.fat >/dev/null
test -f tests/roms/verify-p4-e1-virtual-sd.py
test -d app/build/p4-e4f-candidate
root="$repo/app/build/p4-e4f-candidate/native-runs"
test ! -L "$root"
mkdir -p "$root"
work="$(mktemp -d "$root/actual-XXXXXXXX")"
printf 'P4_E4F_DISPOSABLE_RUN_ONLY\n' > "$work/.e4f-owned"
echo "P4_E4F_RUN_ROOT=$work"
size=134217728
image_rel='save/melonDS DS/dldi_sd_card.bin'
stage="$work/cc0-candidate"
mkdir -p "$stage/save/melonDS DS" "$stage/system"
image="$stage/$image_rel"
truncate -s "$size" "$image"
mkfs.fat -F 16 -n E4FHOST "$image" > "$work/mkfs.log"
fsck.fat -nv "$image" > "$work/preflight-fat.log"
baseline_sha="$(sha256sum "$image" | cut -d' ' -f1)"

run() {
    local core="$1" sha="$2" directory="$3" log="$4"
    PLUMP_HOST_CORE="$core" PLUMP_HOST_CORE_SHA256="$sha" \
        timeout 75 python3 -u tests/roms/verify-p4-e1-virtual-sd.py \
        "$directory" cc0-input 180 > "$log" 2>&1
    grep -F 'retro_unload_game()' "$log" >/dev/null
    fsck.fat -nv "$directory/$image_rel" > "$directory/$(basename "$log").fsck"
    test ! -e "$directory/$image_rel.idx"
}

# Only fresh-image provisioning may write the injected ROM without guest
# DLDI writes. This is NOT a native-game save and must not be classified as
# a clean unchanged session.
run "$candidate" "$candidate_sha" "$stage" "$work/first.log"
mv "$stage/result.json" "$stage/first-result.json"
first_sha="$(sha256sum "$image" | cut -d' ' -f1)"
test "$first_sha" != "$baseline_sha"
cp --sparse=always "$image" "$work/snapshot-before-no-change.img"
stat -c '%b' "$image" > "$work/allocated-blocks.txt"

# Exactly the same ROM is now present; the new opt-in candidate should take
# the read-only compare path. All 128 MiB, including FAT timestamps, must stay
# bit-for-bit identical; no normalization or virtual-SD generation publication.
run "$candidate" "$candidate_sha" "$stage" "$work/no-change.log"
mv "$stage/result.json" "$stage/unchanged-result.json"
cmp "$image" "$work/snapshot-before-no-change.img"
test "$(sha256sum "$image" | cut -d' ' -f1)" = "$first_sha"

# The unmodified E2 pinned host core provides a controlled contrast. It
# reopens the same existing path with FA_CREATE_ALWAYS, writing FAT sectors.
# A timestamp may repeat within FAT's two-second resolution, so the receipt
# (not only the SHA) is the correct evidence of the unwanted old behavior.
reference="$work/unmodified-control"
mkdir -p "$reference/save/melonDS DS" "$reference/system"
cp --sparse=always "$work/snapshot-before-no-change.img" "$reference/$image_rel"
run "$control" "$control_sha" "$reference" "$work/reference.log"
mv "$reference/result.json" "$reference/reference-result.json"

# Adversarial same-path SAME-LENGTH but wrong ROM data. Merely comparing
# names or sizes would incorrectly skip the required reinjection; the
# byte-identical predicate must actually reject it and preserve normal
# upstream behavior. Only mutate this disposable copy.
different="$work/same-name-different-bytes"
mkdir -p "$different/save/melonDS DS" "$different/system"
cp --sparse=always "$work/snapshot-before-no-change.img" "$different/$image_rel"
PYTHONWARNINGS=ignore::UserWarning app/build/p4-e1-b/fat-inspector-venv/bin/python \
    - "$different/$image_rel" <<'PY'
import sys
from pyfatfs.PyFatFS import PyFatFS
fs=PyFatFS(sys.argv[1],read_only=False)
try:
    name='/p3_input_diagnostic.nds'
    assert fs.isfile(name) and fs.getsize(name)==131072
    # r+ changes one in-place byte; opening with 'w' truncates the FAT file
    # and is not a valid test of an existing same-length ROM.
    with fs.openbin(name,'r+') as f:
        f.seek(2048)
        one=f.read(1)
        assert len(one)==1
        f.seek(2048)
        assert f.write(bytes([one[0]^0x11]))==1
finally:fs.close()
PY
changed_before="$(sha256sum "$different/$image_rel" | cut -d' ' -f1)"
test "$changed_before" != "$first_sha"
run "$candidate" "$candidate_sha" "$different" "$work/reinject-mismatch.log"
mv "$different/result.json" "$different/reinject-result.json"
PYTHONWARNINGS=ignore::UserWarning app/build/p4-e1-b/fat-inspector-venv/bin/python \
    - "$different/$image_rel" "$work/snapshot-before-no-change.img" <<'PY'
import sys
from pyfatfs.PyFatFS import PyFatFS
fs=PyFatFS(sys.argv[1],read_only=True)
try:
    name='/p3_input_diagnostic.nds'
    with fs.openbin(name,'r') as f: content=f.read()
finally:fs.close()
base=PyFatFS(sys.argv[2],read_only=True)
try:
    with base.openbin(name,'r') as f: prior=f.read()
    # melonDS patches DLDI code in its *in-memory ROM* before InjectFile;
    # therefore the file on SD is not byte-for-byte the unpatched .nds source.
    assert content==prior, 'candidate failed to reinject the prior core-patched ROM'
finally:base.close()
PY

python3 - "$stage/first-result.json" "$stage/unchanged-result.json" \
        "$reference/reference-result.json" "$different/reinject-result.json" \
        "$baseline_sha" "$first_sha" "$changed_before" <<'PY'
import json,sys
first,unchanged,reference,mismatch=[json.load(open(p)) for p in sys.argv[1:5]]
base_sha,prepared_sha,damaged_sha=sys.argv[5:]
def valid(status):
    assert status['version']==1 and status['state']==4 and status['image_bytes']==128*1024*1024, status
    assert status['first_error']==status['last_error']==status['last_fat_result']==0, status
    for k in ('read_failures','write_failures','dldi_read_failures','dldi_write_failures'):
        assert status[k]==0, status
    assert status['read_only']==status['folder_sync']==0 and status['close_attempted']==status['close_succeeded']==1, status
for result in (first, unchanged, reference, mismatch):
    assert result['frames_rendered']==180, result
    assert result['image_logical_bytes']==134217728 and not result['index_present'], result
    assert result['dldi_close_returned'] is True, result
    valid(result['dldi_status_after_close'])
    assert result['dldi_status_after_close']['dldi_write_calls']==0, result
start=first['dldi_status_after_close']
assert first['image_sha256_before']==base_sha and first['image_sha256_after']==prepared_sha
assert start['sectors_written']>0 and start['dirty']==1, start
assert start['flush_attempted']==start['flush_succeeded']==1
clean=unchanged['dldi_status_after_close']
assert unchanged['image_sha256_before']==unchanged['image_sha256_after']==prepared_sha
assert clean['sectors_written']==0 and clean['dirty']==0, clean
assert clean['flush_attempted']==0 and clean['flush_succeeded']==0,clean
legacy=reference['dldi_status_after_close']
assert legacy['sectors_written']>0 and legacy['dirty']==1,legacy
corrected=mismatch['dldi_status_after_close']
assert corrected['sectors_written']>0 and corrected['dirty']==1,corrected
assert mismatch['image_sha256_before']==damaged_sha
assert mismatch['image_sha256_after']!=damaged_sha
print('P4_E4F_FRESH_BOOT_HOUSEKEEPING_ONLY',start['sectors_written'],
      'sectors; fixture has no guest DLDI writes')
print('P4_E4F_EXACT_UNCHANGED_CLOSE',clean['sectors_written'],
      'sectors; full_128MiB_sha256=',prepared_sha)
print('P4_E4F_UNPATCHED_CONTROL_REINJECTS',legacy['sectors_written'],'sectors')
print('P4_E4F_DIFFERENT_ROM_SAME_FILENAME_AND_LENGTH_REINJECTED',
      corrected['sectors_written'],'sectors')
PY
test "$(stat -c '%s' "$image")" -eq "$size"
test "$(stat -c '%b' "$image")" -le 65536
echo "PASS_P4_E4F_CANDIDATE_SKIPS_BYTE_IDENTICAL_INJECTION_WITH_NATIVE_DLDI_AND_FAT_PROOF"
