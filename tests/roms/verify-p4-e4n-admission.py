#!/usr/bin/env python3
"""Targeted hostile boundaries from owned licensed fixtures; no guest execution."""
from pathlib import Path
import struct,subprocess,sys
ROOT=Path(__file__).resolve().parents[2]
B=ROOT/'app/build/p4-e4n';out=B/'targeted-negative';out.mkdir()
base=(B/'roms/nested/plump_e4n_nested.nds').read_bytes()
cart=(B/'roms/cartridge.nds').read_bytes()
magic=b'\xed\xa5\x8d\xbf Chishm\0'
d=base.index(magic)
def fix(b):
    crc=0xffff
    for x in b[:0x15e]:
        crc^=x
        for _ in range(8):crc=(crc>>1)^(0xa001 if crc&1 else 0)
    struct.pack_into('<H',b,0x15e,crc)
def run(name,source,mutations,reason):
    data=bytearray(source)
    for offset,value in mutations:data[offset:offset+len(value)]=value
    fix(data)
    path=out/(name+'.nds');path.write_bytes(data)
    proof=out/(name+'.proof')
    r=subprocess.run([str(B/'runtime-probe-final'),str(path),str(proof)],capture_output=True,text=True,timeout=10)
    assert r.returncode==2 and reason in r.stderr and not proof.exists(),(name,r.returncode,r.stderr)
    print('REJECT',name,r.stderr.strip())
p32=lambda x:struct.pack('<I',x)
run('secure-short',cart,[(0x2c,p32(0x100))],'Truncated secure area')
run('unaligned-arm',base,[(0x2c,p32(struct.unpack_from('<I',base,0x2c)[0]-1))],'Unaligned ARM boot span')
run('unaligned-dldi',base,[(d,b'\x00'+magic)],'Ambiguous or truncated DLDI header')
run('hidden-dldi',base,[(d+0x100,magic)],'Ambiguous or truncated DLDI header')
run('oversize-dldi',base,[(d+15,b'\x18')],'Invalid DLDI reservation')
run('invalid-zero-span',base,[(0x1c0,p32(0xffffffff)),(0x1cc,p32(0))],'Unsupported encrypted/invalid DSi content')
run('logo-mismatch',cart,[(0xc0,bytes([cart[0xc0]^1]))],'Unrecognized cartridge logo identity')
run('unsupported-unit',base,[(18,b'\x03')],'DSi-exclusive')
run('overflow-arm',base,[(0x2c,p32(0xffffffff))],'Truncated ARM binaries')
run('invalid-dldi-name',base,[(d+0x10,b'A'*48)],'Invalid DLDI reservation')
print('PASS TARGETED E4N NEGATIVE CASES')
