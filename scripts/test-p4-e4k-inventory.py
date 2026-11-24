#!/usr/bin/env python3
"""Negative app inventory tests on a newly owned copy of the E4K history."""
import argparse
import contextlib
import importlib.util
from pathlib import Path
import subprocess
import uuid

spec=importlib.util.spec_from_file_location("inventory",Path(__file__).with_name("p4-e4k-dependency-inventory.py"))
i=importlib.util.module_from_spec(spec);spec.loader.exec_module(i)
p=i.p


@contextlib.contextmanager
def new_object(path, directory=False):
    if directory:path.mkdir()
    else:path.touch(exist_ok=False)
    try:yield
    finally:
        if directory:path.rmdir()
        else:path.unlink()


@contextlib.contextmanager
def changed(path, raw):
    old=path.read_bytes()
    path.write_bytes(raw)
    try:yield
    finally:path.write_bytes(old)


def replace_record(path, fields):
    lines=path.read_bytes().decode("ascii").splitlines()
    prefix="".join(k+"="+fields.get(k,v)+"\n" for k,v in
                   (line.split("=",1) for line in lines[:-1])).encode()
    return prefix+lines[-1].split("=",1)[0].encode()+b"="+p.sha(prefix).encode()+b"\n"


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source",type=Path);parser.add_argument("clone",type=Path)
    parser.add_argument("--pin",action="append",default=[])
    a=parser.parse_args()
    source=p.owned(a.source,i.SCOPE);target=p.owned(a.clone,i.SCOPE)
    p.require(not target.exists() and not target.is_relative_to(source) and
              not source.is_relative_to(target),"fresh disjoint clone required")
    original=i.inspect(source,a.pin)
    p.require(original["quiescent_verified_graphs"],"source graph not verified")
    subprocess.run(["cp","-a","--reflink=always","--",str(source),str(target)],check=True)
    good=i.inspect(target,a.pin)
    p.require(good["quiescent_verified_graphs"],"clone graph invalid")
    alpha=next(g for g in good["graphs"].values() if len(g["generations"])>1)
    rom=alpha["identity"]["rom_sha256"]
    game=target/"e4-only"/("rom-"+rom)
    canonical=game/"canonical"
    manifest=next(canonical.glob("generations/*/manifest.vsd"))
    backup=next((game/"exports").glob("backup-*/backup.vsdb"))
    cases=0
    def blocked(label,reason,pins=a.pin):
        nonlocal cases
        v=i.inspect(target,pins)
        p.require(not v["quiescent_verified_graphs"] and not v["deletion_allowed"] and
                  not v["migration_allowed"] and any(reason in x["reason"] for x in v["blockers"]),
                  label+": did not block: "+str(v["blockers"]))
        print("BLOCKED",label,flush=True);cases+=1
    for name,path,directory,reason in [
        ("unknown-root",target/"unknown.bin",False,"unknown"),
        ("unsupported-checkpoint",target/"checkpoints",True,"unresolved-legacy-save-or-checkpoint"),
        ("detached-provision",target/"e4-only"/("provision-"+str(uuid.uuid4())),True,"unresolved-detached-provision"),
        ("pending",canonical/"PENDING_TRANSACTION.vsd",False,"unresolved-transaction"),
        ("working",canonical/"working"/"session-unresolved",True,"unresolved-working"),
        ("quarantine",canonical/"quarantine"/"unresolved",True,"unresolved-quarantine"),
        ("backup-stage",game/"exports"/(".stage-"+str(uuid.uuid4())),True,"unresolved-backup-stage"),
        ("portable-stage",target/"e4-only/portable-import"/"partial.zip",False,"unresolved-portable-stage")]:
        with new_object(path,directory):blocked(name,reason)
    with changed(manifest,manifest.read_bytes()+b"extra=1\n"):
        blocked("malformed-generation","record field count")
    with changed(manifest,replace_record(manifest,{"checkpoint_id":str(uuid.uuid4())})):
        blocked("unmapped-checkpoint-reference","checkpoint dependency")
    with changed(backup,replace_record(backup,{"source_manifest_sha256":"0"*64})):
        blocked("backup-lineage-conflict","backup source dependency conflict")
    link=target/"linked-object";link.symlink_to(manifest)
    try:blocked("symlink","untrusted-link-or-special")
    finally:link.unlink()
    blocked("missing-explicit-pin","unknown explicit pin",a.pin+[rom+":canonical:"+str(uuid.uuid4())])
    final=i.inspect(target,a.pin)
    # Restoring record bytes changes ctime/mtime; those are deliberately part
    # of the inventory evidence, not part of generation or HEAD identity.
    def graph_identity(v):
        return {rom:{k:g[k] for k in ("identity","generations","heads","backups","pins")}
                for rom,g in v["graphs"].items()}
    p.require(final["quiescent_verified_graphs"] and graph_identity(final)==graph_identity(good),
              "negative clone graph not restored")
    p.require(i.inspect(source,a.pin)==original,"original source changed")
    print("PASS_E4K_INVENTORY_NEGATIVES",cases,flush=True)


if __name__=="__main__":main()
