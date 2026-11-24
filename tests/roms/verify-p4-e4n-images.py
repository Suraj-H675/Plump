#!/usr/bin/env python3
"""Read-only check of E4N fixture histories, including long-name guest bytes."""
import hashlib,json,subprocess,sys
from pathlib import Path
from pyfatfs.PyFatFS import PyFatFS
def digest(path):
    with path.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def record(p,key):
    lines=p.read_bytes().splitlines(keepends=True)
    d=dict(x.decode().rstrip('\n').split('=',1) for x in lines)
    assert len(d)==len(lines) and lines[-1].startswith(key.encode()+b'=')
    assert hashlib.sha256(b''.join(lines[:-1])).hexdigest()==d[key]
    return d
def verify(root,raw,patched,core,kind,expected_count=None):
    rom=digest(raw);expected=digest(patched)
    branch=root/'e4-only'/('rom-'+rom)/'canonical'
    manifests=sorted((int(record(p,'manifest_sha256')['sequence']),p) for p in (branch/'generations').glob('*/manifest.vsd'))
    assert manifests and (expected_count is None or len(manifests)==expected_count)
    prior='none';byseq={}
    payload=bytes((i*17+39)&255 for i in range(3073))
    old='/Pocket Archive/Travel notes/First long journal name.bin'
    new='/Pocket Archive/Travel notes/Renamed long journal name.bin'
    scratch='/Pocket Archive/Travel notes/Temporary scratch.txt'
    for index,(seq,m) in enumerate(manifests,1):
        d=record(m,'manifest_sha256');assert seq==index and d['parent_generation_id']==prior
        prior=d['generation_id'];byseq[seq]=(prior,digest(m))
        assert d['rom_sha256']==rom and d['core_binary_sha256']==core and m.parent.name=='gen-'+prior
        image=m.parent/d['image_path'];assert image.stat().st_size==134217728 and digest(image)==d['image_sha256']
        subprocess.run(['fsck.fat','-n',str(image)],check=True,stdout=subprocess.DEVNULL)
        with PyFatFS(str(image),read_only=True) as fs:
            files=set(fs.walk.files())
            with fs.openbin('/plump-local.nds') as f:assert hashlib.file_digest(f,'sha256').hexdigest()==expected
            assert fs.getsize('/plump-local.nds')==patched.stat().st_size
            if kind=='directory' or seq in (1,4):assert files=={'/plump-local.nds'}
            elif seq==2:
                assert files=={'/plump-local.nds',old,scratch}
                assert fs.readbytes(old)==payload and fs.readbytes(scratch)==payload
            elif seq==3:
                assert files=={'/plump-local.nds',new} and fs.readbytes(new)==payload
            else:raise AssertionError(seq)
        print(kind,seq,d['image_sha256'],sorted(files))
    heads=[]
    for p in branch.glob('HEAD.*'):
        h=record(p,'head_sha256');seq=int(h['sequence'])
        assert (h['generation_id'],h['manifest_sha256'])==byseq[seq]
        heads.append(seq)
    assert sorted(heads)==([1] if len(manifests)==1 else [len(manifests)-1,len(manifests)])
    print('PASS',kind,len(manifests),'HEAD/FAT/payload')
if __name__=='__main__':
    b=Path(sys.argv[1]);core='55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d'
    verify(b/'directory-history/files',b/'roms/directory.nds',b/'directory-proof.nds',core,'directory',1)
    verify(b/'nested-history/files',b/'roms/nested-64m.nds',b/'nested-proof.nds',core,'nested',4)
