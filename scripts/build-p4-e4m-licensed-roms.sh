#!/usr/bin/env bash
# Only original CC0 and pinned local BlocksDS example sources; never user ROMs.
set -euo pipefail
cd "$(dirname "$0")/.."
b=app/build/p4-e4m/roms
sdk=app/build/p3-support-src/blocksds-sdk
test "$(git -C "$sdk" rev-parse HEAD)" = 5153fe216a218d676efdd6baed842ef6899fcfb5
test -z "$(git -C "$sdk" status --porcelain)"
test ! -e "$b"
mkdir -p "$b"
eval "$(/opt/wonderful/bin/wf-config env generate -a)"
for name in paint cartridge; do
  cp -a "tests/roms/p4-e4m-$name" "$b/$name"
  make -C "$b/$name" -j4
done
for example in input/key_input filesystem/nitrofs_posix filesystem/directory; do
  name=${example##*/}
  grep -q 'SPDX-License-Identifier: CC0-1.0' "$sdk/examples/$example/source/main.c"
  cp -a "$sdk/examples/$example" "$b/$name"
  make -C "$b/$name" -j4
done
# Change only our own synthetic header and unused FreeBIOS secure-area
# marker, as in P3. Unlike P3, recompute the header checksum.
python3 - "$b/cartridge/plump_e4m_cartridge.nds" <<'PY'
import pathlib,struct,sys
p=pathlib.Path(sys.argv[1]); b=bytearray(p.read_bytes())
assert b[12:16]==b'####'
arm9,entry=struct.unpack_from('<II',b,0x20)
assert arm9==0x4000 and entry==0x02000800 and b[arm9:arm9+4]==bytes(4)
b[12:16]=b'P4MR'
struct.pack_into('<I',b,arm9,0xe7ffdeff)
crc=0xffff
for x in b[:0x15e]:
    crc^=x
    for _ in range(8):crc=(crc>>1)^(0xa001 if crc&1 else 0)
struct.pack_into('<H',b,0x15e,crc)
p.write_bytes(b)
PY
find "$b" -name '*.nds' -exec sha256sum {} +
