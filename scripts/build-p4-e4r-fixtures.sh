#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
b=app/build/p4-e4r/roms
mkdir "$b"
cp app/build/p4-e4q/roms/{alpha,beta}.nds "$b/"
cp -a tests/roms/p4-e4r-audio "$b/audio-source"
eval "$(/opt/wonderful/bin/wf-config env generate -a)"
make -C "$b/audio-source" -j4
python3 - "$b" <<'PY'
import hashlib,pathlib,struct,sys
b=pathlib.Path(sys.argv[1])
a=bytearray((b/'audio-source/plump_e4r_audio.nds').read_bytes())
assert a[12:16]==b'####'
arm9,entry=struct.unpack_from('<II',a,0x20)
assert arm9==0x4000 and entry==0x02000800 and a[arm9:arm9+4]==bytes(4)
a[12:16]=b'P4MR'
struct.pack_into('<I',a,arm9,0xe7ffdeff)
crc=0xffff
for x in a[:0x15e]:
 crc^=x
 for _ in range(8):crc=(crc>>1)^(0xa001 if crc&1 else 0)
struct.pack_into('<H',a,0x15e,crc)
(b/'audio.nds').write_bytes(a)
for p in sorted(b.glob('*.nds')):print(hashlib.sha256(p.read_bytes()).hexdigest(),p)
PY
