#!/usr/bin/env python3
"""Adversarial host-only E4I checks against exclusively cloned fixture data."""
import argparse
import contextlib
import gzip
import importlib.util
import json
import os
from pathlib import Path
import select
import subprocess
import sys
import uuid

spec=importlib.util.spec_from_file_location("storage",Path(__file__).with_name("p4-e4i-storage-probe.py"))
s=importlib.util.module_from_spec(spec); spec.loader.exec_module(s)
p=s.planmod


def expect(label, fn, message=None):
    try:
        fn()
    except (p.Rejected,OSError,ValueError,EOFError,subprocess.SubprocessError) as error:
        if message is not None and message not in str(error):
            raise AssertionError(label+": wrong failure "+str(error)) from error
        print("REJECTED",label,str(error),flush=True)
        return
    raise AssertionError("Unexpected success: "+label)


@contextlib.contextmanager
def replace(path, raw):
    old=path.read_bytes()
    path.write_bytes(raw)
    try: yield
    finally: path.write_bytes(old)


def changed_record(path, changes):
    lines=path.read_bytes().decode("ascii").splitlines()
    body=[]
    for line in lines[:-1]:
        key,value=line.split("=",1)
        body.append(key+"="+changes.get(key,value)+"\n")
    prefix="".join(body).encode()
    return prefix+lines[-1].split("=",1)[0].encode()+b"="+p.sha(prefix).encode()+b"\n"


@contextlib.contextmanager
def new_entry(path, directory=False):
    if directory: path.mkdir()
    else: path.touch(exist_ok=False)
    try: yield
    finally:
        if directory: path.rmdir()
        else: path.unlink()


@contextlib.contextmanager
def displaced(source,target):
    p.require(not target.exists(),"displacement target exists")
    source.rename(target)
    try: yield
    finally: target.rename(source)


def child_ready(proc, marker):
    if not select.select([proc.stdout],[],[],15)[0] or proc.stdout.readline().strip()!=marker:
        proc.kill(); proc.wait()
        raise AssertionError("Child did not reach controlled barrier")


def main():
    args=argparse.ArgumentParser(description=__doc__)
    args.add_argument("game",type=Path); args.add_argument("representation",type=Path)
    args.add_argument("output",type=Path); args.add_argument("--classes",required=True)
    args=args.parse_args()
    source=p.owned(args.game); rep=p.owned(args.representation); output=p.owned(args.output)
    p.require(not output.exists() and not output.is_relative_to(source) and
              not source.is_relative_to(output),"fresh disjoint negative tree required")
    original=json.loads((rep/"source-plan.json").read_text())
    pins=original["pins"]
    p.require(p.inspect(source,pins)==original,"source plan changed")
    output.mkdir()
    test=output/"game"
    subprocess.run(["cp","-a","--reflink=always","--",str(source),str(test)],check=True)
    audit=lambda:p.inspect(test,pins)
    good=audit()
    g=next(x for ref,x in good["generations"].items() if ref.startswith("canonical:") and x["sequence"]==3)
    manifest=test/g["path"]/"manifest.vsd"
    image=test/g["path"]/p.IMAGE
    branch=next(x for x in good["generations"].values() if x["fields"]["branch_id"]!="canonical")
    bmanifest=test/branch["path"]/"manifest.vsd"
    branch_root=bmanifest.parent.parent.parent
    backup=test/good["backups"][0]["path"]/"backup.vsdb"
    canonical=test/"canonical"

    with replace(manifest,manifest.read_bytes()+b"unknown=1\n"):
        expect("malformed-manifest",audit,"record field count")
    with replace(manifest,manifest.read_bytes().replace(b"status=committed",b"status=corrupted")):
        expect("manifest-checksum",audit,"record checksum")
    with replace(manifest,changed_record(manifest,{"checkpoint_id":str(uuid.uuid4())})):
        expect("unresolved-checkpoint",audit,"checkpoint dependency")
    with replace(manifest,changed_record(manifest,{"parent_generation_id":str(uuid.uuid4())})):
        expect("missing-parent",audit,"parent mismatch")
    with replace(manifest,changed_record(manifest,{"core_binary_sha256":"0"*64})):
        expect("wrong-core",audit,"wrong ROM/core")
    with replace(bmanifest,changed_record(bmanifest,{"parent_generation_id":str(uuid.uuid4())})):
        # Recompute the HEAD too: rejection must be dependency-based, not
        # merely a stale checksum. This is an exclusively owned negative clone.
        head=branch_root/"HEAD.1"
        with replace(head,changed_record(head,{"manifest_sha256":p.file_hash(bmanifest)})):
            expect("missing-cross-branch-source",audit,"missing or cyclic parent")
    with replace(backup,changed_record(backup,{"source_manifest_sha256":"0"*64})):
        expect("backup-source-conflict",audit,"backup source dependency conflict")
    with replace(backup,changed_record(backup,{"source_generation_id":str(uuid.uuid4())})):
        expect("foreign-backup-source",audit,"foreign/missing backup")
    with displaced(canonical/"HEAD.0",output/"displaced-head"):
        expect("missing-rollback-slot",audit,"HEAD slots")
    with displaced(image,output/"displaced-image"):
        expect("missing-image",audit,"unexpected/missing children")
    with image.open("r+b") as f:
        f.seek(32*1024*1024); before=f.read(1)
        f.seek(-1,os.SEEK_CUR);f.write(bytes([before[0]^1]));f.flush();os.fsync(f.fileno())
        try: expect("image-content-corruption",audit,"image SHA mismatch")
        finally:
            f.seek(-1,os.SEEK_CUR);f.write(before);f.flush();os.fsync(f.fileno())
    for label,path,directory,reason in [
        ("pending-transaction",canonical/"PENDING_TRANSACTION.vsd",False,"pending/unknown"),
        ("unknown-branch-object",canonical/"HEAD.stale",False,"pending/unknown"),
        ("working-session",canonical/"working"/"session-test",True,"working or quarantine"),
        ("quarantine",canonical/"quarantine"/"abandoned-test",True,"working or quarantine"),
        ("backup-staging",test/"exports"/(".stage-"+str(uuid.uuid4())),True,"unresolved backup stage"),
        ("detached-provisioning-unknown",test/("provision-"+str(uuid.uuid4())),True,"unknown game-root"),
        ("unknown-root-object",test/"unexpected",False,"unknown game-root")]:
        with new_entry(path,directory): expect(label,audit,reason)
    linked=test/"linked-image"
    linked.symlink_to(image)
    try: expect("symlink",audit,"linked or unknown")
    finally: linked.unlink()
    os.link(image,linked)
    try: expect("hardlink",audit,"linked or unknown")
    finally: linked.unlink()
    expect("missing-explicit-pin",lambda:p.inspect(test,pins+["canonical:"+str(uuid.uuid4())]),"unknown explicit pin")

    proc=subprocess.Popen(["java","-cp",args.classes,"dev.plump.emulator.E4IRetentionGraphProbe",
                           "--hold-lock",str(branch_root/"ACTIVE.lock")],
                          stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True)
    try:
        child_ready(proc,"JAVA_WRITER_LOCK_HELD")
        expect("concurrent-java-branch-writer",audit,"busy writer")
    finally:
        if proc.poll() is None:
            proc.stdin.write("\n");proc.stdin.flush();proc.wait(timeout=15)
    p.require(proc.returncode==0,"Java lock test child failed")
    repaired=audit()
    p.require(repaired["heads"]==good["heads"] and repaired["generations"]==good["generations"] and
              repaired["backups"]==good["backups"],"negative test clone did not restore original data")
    print("PASS_GRAPH_NEGATIVE_MATRIX_NO_SOURCE_MUTATION",flush=True)

    # Test independent archive reconstruction and interrupted materialization.
    catalog=json.loads((rep/"compact-evidence/catalog.json").read_text())
    digest=catalog.pop("catalog_sha256")
    p.require(p.sha(json.dumps(catalog,sort_keys=True,separators=(",",":")).encode())==digest,"catalog SHA")
    item=next(x for x in catalog["objects"] if x["kind"]=="zstd" and x["sequence"]==5)
    encoded=rep/"compact-evidence"/item["path"]
    image_sha=item["image_sha256"]; compressed_sha=item["compressed_sha256"]
    target=output/"denied.img"
    expect("insufficient-capacity",lambda:s.reconstruct(encoded,target,"zstd",compressed_sha,image_sha,p.SIZE-1),
           "insufficient reconstruction capacity")
    p.require(not target.exists(),"capacity denial wrote output")
    expect("wrong-compressed-sha",lambda:s.reconstruct(encoded,output/"wrong-sha.img","zstd","0"*64,image_sha,p.SIZE),
           "compressed object size/hash")
    p.require(not (output/"wrong-sha.img").exists(),"bad archive hash wrote output")
    bad=output/"truncated.zst"; bad.write_bytes(encoded.read_bytes()[:encoded.stat().st_size//2])
    expect("truncated-archive-with-valid-object-hash",lambda:s.reconstruct(bad,output/"truncated.img","zstd",
           p.file_hash(bad),image_sha,p.SIZE))
    expect("wrong-decoded-sha",lambda:s.reconstruct(encoded,output/"wrong-decoded.img","zstd",
           compressed_sha,"0"*64,p.SIZE),"reconstructed image SHA")
    over=output/"oversized.gz"
    with gzip.open(over,"xb") as f:
        for _ in range(129): f.write(bytes(1024*1024))
    expect("bounded-decompression",lambda:s.reconstruct(over,output/"oversized.img","gzip",
           p.file_hash(over),image_sha,p.SIZE),"exceeds exact image length")
    expect("existing-output",lambda:s.reconstruct(encoded,output/"wrong-decoded.img","zstd",
           compressed_sha,image_sha,p.SIZE),"destination exists")
    partial=output/"interrupted.img"
    # Interrupt and retry the SAME historical image/codec, not the latest
    # sample. The already verified reconstruction is an independent source.
    historical_gzip=output/"historical-retry.gz"
    historical_digest=s.compress(rep/"scratch/historical-replay.img",historical_gzip,"gzip")
    # Controlled real process interruption after a durable first 4 MiB.
    code=("import gzip,os,sys,time\n"
          "with gzip.open(sys.argv[1],'rb') as src, open(sys.argv[2],'xb') as dst:\n"
          " dst.write(src.read(4*1024*1024)); dst.flush(); os.fsync(dst.fileno())\n"
          " print('PARTIAL_OUTPUT_SYNCED',flush=True); time.sleep(60)\n")
    proc=subprocess.Popen([sys.executable,"-c",code,str(historical_gzip),str(partial)],
                          stdout=subprocess.PIPE,text=True)
    child_ready(proc,"PARTIAL_OUTPUT_SYNCED");proc.kill();proc.wait(timeout=15)
    p.require(proc.returncode<0 and partial.stat().st_size==4*1024*1024,"controlled interruption did not occur")
    p.require(not (output/"catalog.json").exists(),"unexpected publication")
    recovered=output/"verified-retry.img"
    s.reconstruct(historical_gzip,recovered,"gzip",historical_digest,image_sha,p.SIZE)
    p.require(p.file_hash(recovered)==image_sha,"cold retry mismatch")
    p.require(p.inspect(source,pins)==original,"original source changed during negative tests")
    print("PASS_REAL_PROCESS_INTERRUPTION_AND_VERIFIED_RECONSTRUCTION_RETRY",flush=True)
    print("PASS_E4I_ADVERSARIAL_GATE",flush=True)


if __name__=="__main__":
    main()
