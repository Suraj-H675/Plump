#!/usr/bin/env python3
"""Independent read-only verification of E4M host and Android evidence."""
import hashlib
import json
import struct
import subprocess
import sys
from pathlib import Path
from pyfatfs.PyFatFS import PyFatFS

B=Path(sys.argv[1])
ROM=hashlib.sha256((B/'roms/paint/plump_e4m_paint.nds').read_bytes()).hexdigest()
EXPECTED=(B/'paint-final-proof.nds').read_bytes()
CART=hashlib.sha256((B/'roms/cartridge/plump_e4m_cartridge.nds').read_bytes()).hexdigest()
def sha(b):return hashlib.sha256(b).hexdigest()
def checked(p,field):
    lines=p.read_bytes().splitlines(keepends=True)
    kv=dict(x.decode().rstrip('\n').split('=',1) for x in lines)
    assert len(kv)==len(lines) and lines[-1].startswith(field.encode()+b'=')
    assert sha(b''.join(lines[:-1]))==kv[field]
    return kv
for scope,abi,core,tiles in [
    ('paint-history','x86_64','55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d',[None,[1],[1,2],[1]]),
    ('device-private','arm64-v8a','9846373535250be9aed51256c90d8312bde597d872194d7340f7de148e0983cd',[None,[1],[1,2]])]:
    root=B/scope/'files'/'e4-only'
    branch=root/('rom-'+ROM)/'canonical'
    rows=sorted((int(checked(p,'manifest_sha256')['sequence']),p) for p in (branch/'generations').glob('*/manifest.vsd'))
    assert len(rows)==len(tiles)
    previous='none'; byseq={}
    for seq,p in rows:
        m=checked(p,'manifest_sha256')
        assert m['rom_sha256']==ROM and m['abi']==abi and m['core_binary_sha256']==core
        assert m['parent_generation_id']==previous
        previous=m['generation_id']; byseq[seq]=(m,sha(p.read_bytes()))
        assert p.parent.name=='gen-'+previous
        img=p.parent/m['image_path']
        assert img.stat().st_size==134217728 and sha(img.read_bytes())==m['image_sha256']
        subprocess.run(['fsck.fat','-n',str(img)],check=True,stdout=subprocess.DEVNULL)
        with PyFatFS(str(img),read_only=True) as fs:
            assert fs.readbytes('/plump-local.nds')==EXPECTED
            expected=tiles[seq-1]
            if expected is None: assert sorted(fs.walk.files())==['/plump-local.nds']
            else:
                assert fs.readbytes('/Pocket painting.bin')==bytes(expected)+bytes(192-len(expected))
        print(scope,seq,m['image_sha256'],'tiles',tiles[seq-1])
    heads=[]
    for p in branch.glob('HEAD.*'):
        h=checked(p,'head_sha256');seq=int(h['sequence'])
        assert h['generation_id']==byseq[seq][0]['generation_id']
        assert h['manifest_sha256']==byseq[seq][1]
        heads.append(seq)
    assert sorted(heads)==[len(rows)-1,len(rows)]
    seed=root/'seed.img'
    if seed.exists():
        assert sha(seed.read_bytes())=='14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e'
        subprocess.run(['fsck.fat','-n',str(seed)],check=True,stdout=subprocess.DEVNULL)
    print('PASS HEAD AND FAT',scope)
saves=B/'device-private/files/nds-native-saves'
generations=[]
for p in saves.glob('*.sav'):
    b=p.read_bytes();magic,version,gen,size=struct.unpack('>IIQI',b[:20])
    assert magic==0x504c5356 and version==1 and size==8192 and len(b)==84+size
    assert b[20:52].hex()==CART and sha(b[84:])==b[52:84].hex()
    host=B/('plain-cartridge' if gen==1 else 'cartridge-cold')/'result/sram.bin'
    assert b[84:]==host.read_bytes()
    generations.append(gen)
    print('PASS EEPROM',gen,sha(b[84:]))
assert sorted(generations)==[1,2]
print('PASS E4M INDEPENDENT IMAGES AND EEPROM')
