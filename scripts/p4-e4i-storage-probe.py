#!/usr/bin/env python3
"""Host-only retention representation benchmark; never deletes a generation.

The compact tree is NOT a store: its catalog, HEAD evidence and manifests are
only feasibility evidence. No reader in Plump is changed to interpret them.
All source images stay intact. Only owned temporary reconstruction files may
be retired after SHA/FAT verification; failed outputs remain as evidence.
"""
import argparse
import gzip
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import uuid

spec = importlib.util.spec_from_file_location("plan", Path(__file__).with_name("p4-e4i-retention-plan.py"))
planmod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(planmod)
require, sha, file_hash = planmod.require, planmod.sha, planmod.file_hash
SIZE = planmod.SIZE
MiB = 1024*1024


def timed(fn):
    start=time.monotonic_ns()
    value=fn()
    return value, round((time.monotonic_ns()-start)/1e6,3)


def sync_dir(path):
    fd=os.open(path,os.O_RDONLY|os.O_DIRECTORY)
    try: os.fsync(fd)
    finally: os.close(fd)


def sync_file(path):
    with path.open("rb") as fd: os.fsync(fd.fileno())
    sync_dir(path.parent)


def measurement(path):
    s=path.stat()
    return {"logical":s.st_size,"allocated":s.st_blocks*512}


def put_bytes(target, raw):
    with target.open("xb") as f:
        f.write(raw); f.flush(); os.fsync(f.fileno())
    sync_dir(target.parent)


def clone(source,target,flags):
    require(not target.exists() and not target.is_symlink(),"copy destination already exists")
    subprocess.run(["cp",*flags,"--",str(source),str(target)],check=True)
    sync_file(target)


def compress(source,target,codec):
    require(not target.exists(),"compressed destination exists")
    with target.open("xb") as out:
        if codec=="gzip":
            with source.open("rb") as src, gzip.GzipFile(fileobj=out,mode="wb",compresslevel=6,mtime=0,filename="") as dst:
                shutil.copyfileobj(src,dst,MiB)
        elif codec=="zstd":
            subprocess.run(["zstd","-q","-3","-c","--",str(source)],stdout=out,check=True)
        else: raise planmod.Rejected("unknown codec")
        out.flush(); os.fsync(out.fileno())
    sync_dir(target.parent)
    return file_hash(target)


def reconstruct(archive,target,codec,compressed_sha,image_sha,admission,limit=SIZE):
    """Bounded decode, exclusive target, full SHA, FAT check; never overwrites."""
    require(limit==SIZE and planmod.is_hash(image_sha) and planmod.is_hash(compressed_sha),
            "invalid reconstruction contract")
    require(admission>=SIZE and shutil.disk_usage(target.parent).free>=SIZE,
            "insufficient reconstruction capacity")
    require(planmod.regular(archive).st_size<=SIZE+MiB and file_hash(archive)==compressed_sha,
            "compressed object size/hash mismatch")
    require(not target.exists() and not target.is_symlink(),"reconstruction destination exists")
    proc=None
    try:
        if codec=="gzip":
            stream=gzip.open(archive,"rb")
        elif codec=="zstd":
            proc=subprocess.Popen(["zstd","-q","-d","-c","--",str(archive)],stdout=subprocess.PIPE)
            stream=proc.stdout
        else: raise planmod.Rejected("unsupported reconstruction codec")
        with stream, target.open("xb") as out:
            length=0
            while data:=stream.read(MiB):
                length+=len(data)
                require(length<=limit,"decoded output exceeds exact image length")
                out.write(data)
            require(length==SIZE,"decoded output truncated")
            if proc is not None: require(proc.wait(timeout=15)==0,"zstd decode failed")
            out.flush(); os.fsync(out.fileno())
        sync_dir(target.parent)
        require(file_hash(target)==image_sha,"reconstructed image SHA mismatch")
        check=subprocess.run(["fsck.fat","-n",str(target)],capture_output=True,timeout=30)
        require(check.returncode==0,"reconstructed FAT invalid")
    finally:
        if proc is not None and proc.poll() is None:
            proc.kill(); proc.wait()


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("game",type=Path)
    parser.add_argument("out",type=Path)
    parser.add_argument("--pin",action="append",default=[])
    args=parser.parse_args()
    source=planmod.owned(args.game)
    out=planmod.owned(args.out)
    require(not out.exists() and not out.is_relative_to(source) and not source.is_relative_to(out),
            "output must be a fresh disjoint owned tree")
    out.mkdir()
    plan=planmod.inspect(source,args.pin)
    put_bytes(out/"source-plan.json",json.dumps(plan,sort_keys=True,indent=2).encode()+b"\n")
    compact=out/"compact-evidence"; compact.mkdir()
    scratch=out/"scratch"; scratch.mkdir()
    metrics=out/"measurements"; metrics.mkdir()
    raw_dir=compact/"raw"; raw_dir.mkdir()
    cold_dir=compact/"cold"; cold_dir.mkdir()
    lineage=compact/"lineage"; lineage.mkdir()
    catalog={"format":"E4I_NON_AUTHORITATIVE_REPRESENTATION","version":1,
             "source_plan_sha256":plan["plan_sha256"],"objects":[],"head_evidence":[]}
    allgens=plan["generations"]
    latest=max((g for ref,g in allgens.items() if ref.startswith("canonical:")),key=lambda g:g["sequence"])
    sample=source/latest["path"]/planmod.IMAGE
    expected=latest["fields"]["image_sha256"]
    comparisons={}
    for label,flags in [("dense",["--reflink=never","--sparse=never"]),
                        ("sparse",["--reflink=never","--sparse=always"]),
                        ("reflink",["--reflink=always"])]:
        target=metrics/(label+".img")
        _,elapsed=timed(lambda:clone(sample,target,flags))
        require(file_hash(target)==expected,label+" copy differs")
        comparisons[label]={**measurement(target),"copy_ms":elapsed}
    cow=metrics/"reflink.img"
    before=measurement(cow)
    with cow.open("r+b") as f:
        f.seek(32*MiB); f.write(b"\x5a"*4096); f.flush(); os.fsync(f.fileno())
    require(file_hash(sample)==expected and file_hash(cow)!=expected,"COW isolation failed")
    comparisons["reflink_mutation"]={"before":before,"after":measurement(cow),
                                     "source_preserved":True,"written_bytes":4096}
    allocated=metrics/"preallocated.img"
    with allocated.open("xb") as f:
        os.posix_fallocate(f.fileno(),0,SIZE); os.fsync(f.fileno())
    comparisons["preallocated"] = measurement(allocated)
    for codec in ("gzip","zstd"):
        archive=metrics/("sample."+codec)
        digest,elapsed=timed(lambda:compress(sample,archive,codec))
        recovered=scratch/("sample-"+codec+".img")
        _,decode=timed(lambda:reconstruct(archive,recovered,codec,digest,expected,SIZE))
        comparisons[codec]={**measurement(archive),"compress_ms":elapsed,"restore_ms":decode,
                             "restored_allocated":measurement(recovered)["allocated"]}
        # Independent source plus verified archive remain; only scratch is retired.
        recovered.unlink()
    # Incompressible control: no assumed compression ratio for arbitrary games.
    entropy=metrics/"entropy.img"
    with entropy.open("xb") as f:
        for _ in range(16): f.write(os.urandom(MiB))
        f.flush(); os.fsync(f.fileno())
    for codec in ("gzip","zstd"):
        encoded=metrics/("entropy."+codec)
        _,elapsed=timed(lambda:compress(entropy,encoded,codec))
        comparisons["entropy_"+codec]={**measurement(encoded),"compress_ms":elapsed,
                                       "source_logical":entropy.stat().st_size}
    # Preserve every historical byte in this representation; no lineage erasure.
    budget=1024*MiB
    reserved_scratch=SIZE
    replay_entry=None
    def used():
        return sum(p.stat().st_size for p in compact.rglob("*") if p.is_file())
    def admit(peak):
        require(used()+peak+reserved_scratch<=budget,"representation budget exceeded")
    for ref,g in sorted(allgens.items()):
        gid=g["fields"]["generation_id"]
        original=source/g["path"]/planmod.IMAGE
        meta=source/g["path"]/"manifest.vsd"
        put_bytes(lineage/(gid+".vsd"),meta.read_bytes())
        require(file_hash(lineage/(gid+".vsd"))==g["manifest_sha256"],"lineage copy mismatch")
        image_sha=g["fields"]["image_sha256"]
        entry={"ref":ref,"sequence":g["sequence"],"image_sha256":image_sha,
               "manifest_sha256":g["manifest_sha256"],"parent":g["parent"]}
        if g["representation"]=="raw-required":
            target=raw_dir/(gid+".img")
            admit(SIZE)
            _,elapsed=timed(lambda:clone(original,target,["--reflink=never","--sparse=never"]))
            require(file_hash(target)==image_sha,"raw protected image copy mismatch")
            entry.update(kind="raw",copy_ms=elapsed)
        else:
            target=cold_dir/(gid+".zst")
            # Worst-case reservation for one compression operation; fail closed,
            # not based on this fixture's very high compression ratio.
            admit(SIZE+MiB)
            digest,elapsed=timed(lambda:compress(original,target,"zstd"))
            require(target.stat().st_size<=SIZE+MiB,"compressed output exceeded reservation")
            recovered=scratch/(gid+".img")
            _,decode=timed(lambda:reconstruct(target,recovered,"zstd",digest,image_sha,SIZE))
            entry.update(kind="zstd",compressed_sha256=digest,compress_ms=elapsed,restore_ms=decode)
            if ref==next((r for r,v in allgens.items() if r.startswith("canonical:") and v["sequence"]==5),None):
                replay_entry=entry
            recovered.unlink()
        entry.update(path=str(target.relative_to(compact)),**measurement(target))
        catalog["objects"].append(entry)
    for backup in plan["backups"]:
        directory=source/backup["path"]
        bid=backup["id"]
        target=raw_dir/("backup-"+bid+".img")
        admit(SIZE)
        _,elapsed=timed(lambda:clone(directory/planmod.IMAGE,target,["--reflink=never","--sparse=never"]))
        require(file_hash(target)==backup["image_sha256"],"backup copy differs")
        put_bytes(lineage/("backup-"+bid+".vsdb"),(directory/"backup.vsdb").read_bytes())
        require(file_hash(lineage/("backup-"+bid+".vsdb"))==backup["manifest_sha256"],"backup metadata differs")
        catalog["objects"].append({"kind":"backup-raw","backup_id":bid,"source":backup["source"],
                "image_sha256":backup["image_sha256"],"manifest_sha256":backup["manifest_sha256"],
                "path":str(target.relative_to(compact)),"copy_ms":elapsed,**measurement(target)})
    for ref,digest in sorted(plan["heads"].items()):
        g=allgens[ref]; branch_root=(source/g["path"]).parent.parent
        head=branch_root/("HEAD."+str(g["sequence"]%2))
        evidence=lineage/(g["fields"]["generation_id"]+".head-evidence")
        put_bytes(evidence,head.read_bytes())
        require(file_hash(evidence)==digest,"HEAD evidence differs")
        catalog["head_evidence"].append({"ref":ref,"sha256":digest,"path":str(evidence.relative_to(compact))})
    # Verify every source again under locks, not a stale initial plan.
    require(planmod.inspect(source,args.pin)==plan,"source graph changed during benchmark")
    catalog["catalog_sha256"]=sha(json.dumps(catalog,sort_keys=True,separators=(",",":")).encode())
    put_bytes(compact/"catalog.json",json.dumps(catalog,sort_keys=True,indent=2).encode()+b"\n")
    require(used()+reserved_scratch<=budget,"final representation budget exceeded")
    # Materialize one replay image only after all other reconstruction scratch
    # has been retired; the reserved 128 MiB covers exactly one such output.
    require(replay_entry is not None,"missing cold replay candidate")
    replay=scratch/"historical-replay.img"
    reconstruct(compact/replay_entry["path"],replay,"zstd",
                replay_entry["compressed_sha256"],replay_entry["image_sha256"],SIZE)
    compact_files=[p for p in compact.rglob("*") if p.is_file()]
    report={"comparisons":comparisons,"source_images":len(allgens)+len(plan["backups"]),
            "source_image_logical":SIZE*(len(allgens)+len(plan["backups"])),
            "source_image_st_blocks_sum":sum(g["allocated_bytes"] for g in allgens.values())+
                     sum(b["allocated_bytes"] for b in plan["backups"]),
            "compact_files_logical":sum(p.stat().st_size for p in compact_files),
            "compact_files_st_blocks_sum":sum(p.stat().st_blocks*512 for p in compact_files),
            "budget_bytes":budget,"reserved_reconstruction_bytes":reserved_scratch,
            "historical_replay":str(replay.relative_to(out)),
            "actual_generation_deletions":0,"production_migration":False,
            "note":"st_blocks sums are per-file accounting, not unique physical extents or flash write counters"}
    put_bytes(out/"metrics.json",json.dumps(report,sort_keys=True,indent=2).encode()+b"\n")
    print(json.dumps(report,indent=2))
    print("PASS_E4I_NON_AUTHORITATIVE_COMPACT_REPRESENTATION")


if __name__=="__main__":
    main()
