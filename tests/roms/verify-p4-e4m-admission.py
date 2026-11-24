#!/usr/bin/env python3
import hashlib
from pathlib import Path
import struct
import subprocess
import time
import json
import sys
ROOT=Path(__file__).resolve().parents[2]
BUILD=ROOT/"app/build/p4-e4m"
probe=BUILD/(sys.argv[1] if len(sys.argv)>1 else "runtime-probe")
base=(BUILD/"roms/paint/plump_e4m_paint.nds").read_bytes()
bad=BUILD/(sys.argv[2] if len(sys.argv)>2 else "negative")
bad.mkdir()
magic=b'\xed\xa5\x8d\xbf Chishm\0'
off=base.find(magic)
assert off>0

def crc(data):
    v=0xffff
    for x in data[:0x15e]:
        v^=x
        for _ in range(8):v=(v>>1)^(0xa001 if v&1 else 0)
    struct.pack_into("<H",data,0x15e,v)
def mutate(name,offset,value,fix=False):
    d=bytearray(base); d[offset:offset+len(value)]=value
    if fix:crc(d)
    (bad/(name+".nds")).write_bytes(d)
def reject(path,reason,proof=False):
    out=bad/(path.stem+".proof")
    args=[str(probe),str(path)]+([str(out)] if proof else [])
    t=time.monotonic_ns()
    r=subprocess.run(args,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,timeout=15)
    assert r.returncode==2,(path,r.returncode,r.stdout)
    assert reason in r.stdout,(path,reason,r.stdout)
    assert not out.exists()
    print("REJECT",path.name,reason,(time.monotonic_ns()-t)//1000000,"ms")
(bad/"truncated.nds").write_bytes(base[:2048])
(bad/"truncated-arm.nds").write_bytes(base[:32768])
(bad/"random.nds").write_bytes(bytes(8192))
with (bad/"oversized.nds").open("wb") as f:f.truncate(64*1024*1024+1)
mutate("crc",12,b"ABCD")
mutate("arm-overlap",0x30,base[0x20:0x24],True)
mutate("arm-overflow",0x2c,struct.pack("<I",0xffffffff),True)
mutate("invalid-dldi-reservation",off+15,b"\x01")
mutate("invalid-dldi-relocation",off+0x40,struct.pack("<I",0x70000000))
mutate("invalid-dldi-name",off+0x10,b"A"*48)
mutate("unsupported-dsi",18,b"\x03",True)
mutate("invalid-fat",0x48,struct.pack("<II",0xffff0000,8),True)
mutate("encrypted-dsi",0x1c,b"\x03",True)
for name,reason in [
    ("truncated","ROM size"),("truncated-arm","Truncated ARM"),("random","Header CRC"),
    ("oversized","Unbounded input"),("crc","Header CRC"),("arm-overflow","Truncated ARM"),
    ("arm-overlap","Overlapping ARM binaries"),("invalid-dldi-reservation","Invalid DLDI reservation"),("invalid-dldi-relocation","Invalid DLDI relocation"),
    ("invalid-dldi-name","Invalid DLDI reservation"),("unsupported-dsi","DSi-exclusive"),
    ("invalid-fat","Truncated ROM metadata"),("encrypted-dsi","Unsupported encrypted/invalid DSi")
]:
    reject(bad/(name+".nds"),reason,True)
reject(BUILD/"roms/key_input/input_keys.nds","Explicit SD requires",True)
print("PASS_MALFORMED_AND_UNSUPPORTED_ADMISSION")
