#!/usr/bin/env python3
"""Read-only app-wide audit of an E4K-owned HOST files tree.

The global POSIX lock interoperates with StorageOwnership's Java lease.
Never creates a lock, repairs an object, or authorizes reclamation.
"""
import argparse
import fcntl
import importlib.util
import json
from pathlib import Path
import stat
import subprocess
import sys

spec=importlib.util.spec_from_file_location("e4i",Path(__file__).with_name("p4-e4i-retention-plan.py"))
p=importlib.util.module_from_spec(spec);spec.loader.exec_module(p)
SCOPE=p.REPO/"app/build/p4-e4k"
LOCK="E4K_STORAGE.lock"
SEED="14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e"
ROMS={
    "1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588",
    "e01a1934e49732c6266bef6b51e64ae74ae5d0d5a426d802cf311f29854823e5",
    "109b7c302ade948e73b8b52081c37a380d8f1ea6a4c1be2cee062e1cd304482d"}


def classify(path, mode):
    parts=path.parts
    if not parts:return "ownership-root"
    if path==Path(LOCK):return "ownership-lock"
    if parts[0]!="e4-only":
        if parts[0] in {"checkpoints","historical-branches","active-timelines",
                        "native-saves","nds-native-saves","native-save-promotions"}:
            return "unresolved-legacy-save-or-checkpoint"
        if parts[0] in {"session-receipts","nds-system","nds-core-data","e4k-coordinated-evidence.log"}:
            return "auxiliary-unverified"
        return "unknown"
    if len(parts)==1:return "native-sd-root"
    top=parts[1]
    if top=="seed.img":return "seed"
    if top.startswith("provision-"):return "unresolved-detached-provision"
    if top.startswith("seed-") or top.startswith("allocation-probe-"):return "unresolved-allocation-stage"
    if top in {"portable-verification","portable-import"}:
        return "scratch-container" if len(parts)==2 and stat.S_ISDIR(mode) else "unresolved-portable-stage"
    if not top.startswith("rom-") or top[4:] not in ROMS:return "unknown"
    if "quarantine" in parts and len(parts)>parts.index("quarantine")+1:return "unresolved-quarantine"
    if "working" in parts and len(parts)>parts.index("working")+1:return "unresolved-working"
    if any(x=="PENDING_TRANSACTION.vsd" or x.startswith("HEAD.tmp") for x in parts):
        return "unresolved-transaction"
    if any(x.startswith(".stage-") for x in parts):return "unresolved-backup-stage"
    if "exports" in parts:return "backup-graph"
    return "generation-graph"


def physical(root):
    # The strict graph parser rejects links; the inventory ALSO records every
    # unknown object, without opening linked or live mutable content.
    out={}
    def visit(path):
        s=path.lstat()
        rel=path.relative_to(root)
        key=str(rel)
        if len(out)>=50000 or len(rel.parts)>32:raise p.Rejected("inventory bound exceeded")
        regular=stat.S_ISREG(s.st_mode) and s.st_nlink==1
        directory=stat.S_ISDIR(s.st_mode)
        kind=classify(rel,s.st_mode) if regular or directory else "untrusted-link-or-special"
        out[key]={"kind":kind,"logical_bytes":s.st_size,"allocated_bytes":s.st_blocks*512,
                  "inode":s.st_ino,"device":s.st_dev,"mode":s.st_mode,
                  "mtime_ns":s.st_mtime_ns,"ctime_ns":s.st_ctime_ns}
        if directory:
            for item in sorted(path.iterdir()):visit(item)
    visit(root)
    return out


def inspect(root,pins=()):
    root=p.owned(root,SCOPE)
    lock=root/LOCK
    p.require(p.regular(lock).st_size==0,"invalid permanent ownership lock")
    with lock.open("r+b") as fd:
        try:fcntl.lockf(fd,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except OSError as e:raise p.Rejected("global storage ownership busy") from e
        before=physical(root)
        blockers=[]
        graphs={}
        for name,item in before.items():
            if item["kind"].startswith(("unresolved-","unknown","untrusted-","auxiliary-")):
                blockers.append({"path":name,"reason":item["kind"]})
        pin_groups={}
        for pin in pins:
            rom,branch,gid=pin.split(":")
            p.require(rom in ROMS and p.branch_id(branch) and p.is_uuid(gid),"malformed pin")
            pin_groups.setdefault(rom,[]).append(branch+":"+gid)
        native=root/"e4-only"
        if native.is_dir() and not native.is_symlink():
            seed=native/"seed.img"
            if seed.exists():
                try:
                    p.require(p.regular(seed).st_size==p.SIZE and p.file_hash(seed)==SEED,"seed identity")
                except (p.Rejected,OSError) as e:blockers.append({"path":str(seed.relative_to(root)),"reason":str(e)})
            for game in sorted(native.iterdir()):
                if not game.name.startswith("rom-") or game.name[4:] not in ROMS:continue
                rom=game.name[4:]
                try:
                    graphs[rom]=p.inspect(game,pin_groups.pop(rom,[]),scope=SCOPE,
                                          expected_identity={**p.IDENTITY,"rom_sha256":rom})
                except (p.Rejected,OSError,ValueError,subprocess.SubprocessError) as e:
                    blockers.append({"path":str(game.relative_to(root)),"reason":str(e)})
        for rom in pin_groups:blockers.append({"path":"pin:"+rom,"reason":"unknown game for pin"})
        after=physical(root)
        if before!=after:
            blockers.append({"path":".","reason":"inventory changed; active or uncoordinated writer"})
        # No claim of authoritative global quiescence if any dependency is
        # uncertain. Even a clean report has no deletion/migration authority.
        result={"format":"E4K_READ_ONLY_APP_INVENTORY","version":1,
                "global_lease_acquired":True,"inventory_stable":before==after,
                "quiescent_verified_graphs":not blockers,"deletion_allowed":False,
                "migration_allowed":False,"objects":before,"graphs":graphs,
                "allocated_bytes":sum(x["allocated_bytes"] for x in before.values()),
                "pins":sorted(set(pins)),"blockers":blockers,
                "external_saf_inventory":"unresolved; never infer external document retention"}
        result["inventory_sha256"]=p.sha(json.dumps(result,sort_keys=True,separators=(",",":")).encode())
        return result


if __name__=="__main__":
    a=argparse.ArgumentParser(description=__doc__)
    a.add_argument("root",type=Path);a.add_argument("--pin",action="append",default=[])
    args=a.parse_args()
    try:print(json.dumps(inspect(args.root,args.pin),sort_keys=True,indent=2))
    except (p.Rejected,OSError,ValueError,subprocess.SubprocessError) as e:
        print("E4K_INVENTORY_REJECTED: "+str(e),file=sys.stderr);sys.exit(1)
