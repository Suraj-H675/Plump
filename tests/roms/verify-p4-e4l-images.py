#!/usr/bin/env python3
"""Read-only independent E4L image verifier (pyfatfs and fsck.fat).
Guest-specific assertions are in the evidence harness, never the publication path.
"""
import argparse
import hashlib
import json
import struct
import subprocess
from pathlib import Path
from pyfatfs.PyFatFS import PyFatFS

PINS = {
    'example': ('b95e477d2d31cb0b0ec17ccc76009da82a2c7335c8728f74f6670178896ca1e4',
                'df25b4d13335d4fc9bf13739812e7d42e5833c4f5c39371301cab922e8aae91c', 262144),
    'multi': ('5e14c63ddf9d7c1260105bc62f4674f0c11504de42ae795047bdb353acc0b642',
              '06b60fc673004a17264c8e556bf342a3c44b668546c489ba966721e5996fbd40', 524288),
}
CORES = {'x86_64': '55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d',
         'arm64-v8a': '9846373535250be9aed51256c90d8312bde597d872194d7340f7de148e0983cd'}


def sha(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()


def manifest(path):
    data=path.read_bytes()
    rows=data.splitlines(keepends=True)
    entries=dict(x.decode().rstrip('\n').split('=',1) for x in rows)
    assert len(rows)==len(entries)
    assert rows[-1].startswith(b'manifest_sha256=')
    assert hashlib.sha256(b''.join(rows[:-1])).hexdigest()==entries['manifest_sha256']
    return entries


def inspect(root, label, abi):
    rom, patched, size=PINS[label]
    branch=root/'e4-only'/('rom-'+rom)/'canonical'
    entries=[]
    for m in (branch/'generations').glob('gen-*/manifest.vsd'):
        kv=manifest(m)
        entries.append((int(kv['sequence']),m,kv))
    assert entries
    records=[]
    prior='none'
    for index,(seq,m,kv) in enumerate(sorted(entries),1):
        assert seq==index
        assert kv['parent_generation_id']==prior
        prior=kv['generation_id']
        assert m.parent.name=='gen-'+prior
        assert kv['rom_sha256']==rom and kv['abi']==abi and kv['core_binary_sha256']==CORES[abi]
        assert kv['image_path']=='melonDS DS/dldi_sd_card.bin'
        img=m.parent/kv['image_path']
        assert not img.is_symlink() and img.stat().st_size==134217728
        assert sha(img)==kv['image_sha256']
        subprocess.run(['fsck.fat','-n',str(img)],check=True,stdout=subprocess.DEVNULL)
        fs=PyFatFS(str(img),read_only=True)
        try:
            payload=fs.readbytes('/plump-local.nds')
            assert len(payload)==size and hashlib.sha256(payload).hexdigest()==patched
            record={'sequence':seq,'id':prior,'sha256':kv['image_sha256'],
                    'allocated_bytes':img.stat().st_blocks*512,'files':sorted(fs.walk.files())}
            if seq==1:
                assert record['files']==['/plump-local.nds']
            elif label=='multi':
                visits=int(fs.readbytes('/WORLD/VISITS.TXT'))
                terrain=fs.readbytes('/WORLD/TERRAIN.BIN')
                assert visits>0 and len(terrain)==(7311 if visits%2 else 1025)
                assert terrain==bytes((i*29+visits*17)&255 for i in range(len(terrain)))
                record.update(visits=visits,terrain_bytes=len(terrain),
                              terrain_sha256=hashlib.sha256(terrain).hexdigest())
            else:
                counts=struct.unpack('<15I',fs.readbytes('/plump-local.sav'))
                assert counts[0]>0
                record['counts']=counts
            records.append(record)
        finally:
            fs.close()
    print(json.dumps({'fixture':label,'abi':abi,'generations':records},indent=2))
    return records


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('files_root',type=Path)
    p.add_argument('fixture',choices=PINS)
    p.add_argument('abi',choices=CORES)
    p.add_argument('--host-journey',action='store_true')
    a=p.parse_args()
    rows=inspect(a.files_root,a.fixture,a.abi)
    if a.host_journey:
        assert len(rows)==4
        if a.fixture=='multi':
            assert [r['visits'] for r in rows[1:]]==[1,2,2]
        else:
            assert [r['counts'][0] for r in rows[1:]]==[2,4,5]
    print('PASS_INDEPENDENT_E4L_FILESYSTEM_AND_HISTORY')
