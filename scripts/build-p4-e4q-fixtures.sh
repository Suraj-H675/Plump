#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
python3 - <<'PY'
import pathlib,hashlib,struct
source=pathlib.Path('app/build/p4-e4m/roms/cartridge/plump_e4m_cartridge.nds')
b=bytearray(source.read_bytes())
assert hashlib.sha256(b).hexdigest()=='fb4a27fc4f26179ae6e6dcef28d028798f66c8d46ea6fe7684aca7e0759449f6'
# Preserve the cartridge's known retail classification/game code and guest bytes.
b[:12]=b'PLUMP Q BETA'
crc=0xffff
for x in b[:0x15e]:
    crc^=x
    for _ in range(8): crc=(crc>>1)^(0xa001 if crc&1 else 0)
struct.pack_into('<H',b,0x15e,crc)
p=pathlib.Path('app/build/p4-e4q/roms')
p.mkdir(exist_ok=False)
(p/'alpha.nds').write_bytes(source.read_bytes())
(p/'beta.nds').write_bytes(b)
for f in sorted(p.iterdir()):print(hashlib.sha256(f.read_bytes()).hexdigest(),f)
PY
