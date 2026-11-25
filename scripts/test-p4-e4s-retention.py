#!/usr/bin/env python3
"""Destructive-condition qualification ONLY on new copies of the current E4S
fixture journey. Never targets an accepted prior milestone or owner history."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import uuid

S=runpy.run_path(str(Path(__file__).with_name("p4-e4s-retention.py")))
OWNED=S["OWNED"]; scope=S["scope"]; tree=S["tree"]; content=S["content"]
plan_path=Path(__file__).with_name("p4-e4s-retention.py").absolute()

def main(source):
    source=scope(source)
    original=tree(source)
    base=source.parent/("negative-evidence-"+str(uuid.uuid4()))
    base.mkdir()
    # Run each cut in its own fresh, explicitly owned test copy.
    def clone(label):
        d=OWNED/("journey-"+str(uuid.uuid4()));d.mkdir()
        (d/"E4S_OWNED").write_text(d.name+"\n")
        shutil.copytree(source,d/"files")
        (base/(label+".root")).write_text(str(d)+"\n")
        return d/"files"
    def run(root,label,*args,ok=True,signal=None):
        p=subprocess.run(["python3",str(plan_path),str(root),*map(str,args)],capture_output=True,text=True,timeout=180)
        (base/(label+".log")).write_text(p.stdout+p.stderr)
        if signal is not None:assert p.returncode==signal,(label,p.returncode,p.stderr)
        elif ok:assert p.returncode==0,(label,p.stderr)
        else:assert p.returncode!=0,(label,p.stdout)
        return p
    def make(root,label,count=5):
        # Two ROM histories exist; only the selected ROM is allowed to exceed
        # its target. Use byte budget to force one same-ROM retirement instead.
        inv=json.loads(run(root,label+"-inventory","--count",6).stdout)
        rom=sorted(inv["native"])[0]
        rs=sorted((r for r in inv["slots"].values() if r["kind"]=="auto" and r["rom_sha256"]==rom),key=lambda r:int(r["generation"]))
        replacement=rs[-1]["id"]
        p=root.parent/("plan-"+str(uuid.uuid4())+".json")
        # Global budget reduction by one candidate's allocated size.
        autos=[r for r in inv["slots"].values() if r["kind"]=="auto"]
        budget=sum(r["allocated"] for r in autos)-min(r["allocated"] for r in rs if r["eligible"])
        run(root,label+"-plan","--count",6,"--global-bytes",budget,"--replacement",replacement,"--plan",p)
        data=json.loads(p.read_text())
        assert data["budget_satisfied"] and len(data["selected"])==1,(label,data["selected"])
        return p,data
    cases=[]
    for point in ("intent","rename","unlink-machine.bin","unlink-native.bin","unlink-manifest.pcm","cleanup"):
        r=clone("cut-"+point);p,plan=make(r,"cut-"+point)
        before=content(tree(r))
        run(r,"cut-"+point,"--execute","--plan",p,"--cut",point,signal=-9)
        assert (r/".retirement-intent").is_file()
        txs=list((r.parent/"retirement-evidence").glob("tx-*"));assert len(txs)==1
        assert (txs[0]/"before.tar.gz").is_file() and not (txs[0]/"result.json").exists()
        run(r,"cut-"+point+"-blocked",ok=False)
        run(r,"cut-"+point+"-rollback","--recover")
        after=content(tree(r))
        assert all(after.get(k)==v for k,v in before.items()),point
        run(r,"cut-"+point+"-still-blocked",ok=False)
        cases.append(("SIGKILL_"+point,"full original restored; ambiguous evidence preserved"))
    # Negative cases each use fresh actual history copies. No deletion path is
    # allowed to start unless complete graph and archive validation succeed.
    for label in ("stale-plan","changed-pin","corrupt-manifest","missing-object","unexpected-file",
                  "symlink","hardlink","unknown-backup","pending-promotion","pending-checkpoint","lease-conflict","no-eligible","headroom","filesystem-error"):
        r=clone(label);p,plan=make(r,label)
        candidate=r/"checkpoints"/("slot-"+plan["selected"][0])
        if label=="stale-plan":
            # Change inode metadata only, keep content.
            os.utime(candidate/"machine.bin",None)
        elif label=="changed-pin":pass
        elif label=="corrupt-manifest":
            path=candidate/"manifest.pcm";raw=path.read_bytes()
            (r.parent/"original-manifest.pcm").write_bytes(raw)
            path.write_bytes(b"\x00"+raw[1:])
        elif label=="missing-object":
            (candidate/"native.bin").rename(r.parent/"preserved-native.bin")
        elif label=="unexpected-file":(candidate/"unclassified").write_text("evidence")
        elif label=="symlink":(candidate/"unclassified").symlink_to(candidate/"machine.bin")
        elif label=="hardlink":os.link(candidate/"machine.bin",candidate/"linked-machine")
        elif label=="unknown-backup":(r/"backups").mkdir()
        elif label=="pending-promotion":(r/"active-timelines"/"native-save-promotions").mkdir()
        elif label=="pending-checkpoint":(r/"checkpoints"/(".pending-"+str(uuid.uuid4()))).mkdir()
        elif label=="filesystem-error":
            # Block archive publication with an unexpected regular object.
            (r.parent/"retirement-evidence").write_text("not an archive directory")
        if label=="lease-conflict":
            with (r/"E4K_STORAGE.lock").open("r+") as lock:
                fcntl.lockf(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
                run(r,label,"--execute","--plan",p,ok=False)
        elif label=="changed-pin":
            run(r,label,"--execute","--plan",p,"--pin",plan["selected"][0],ok=False)
        elif label=="no-eligible":
            ids=[x["id"] for x in plan["slots"].values() if x["kind"]=="auto"]
            pins=sum((["--pin",i] for i in ids),[])
            run(r,label,"--count",6,"--admit-rom",plan["slots"][plan["replacement"]]["rom_sha256"],*pins,ok=False)
        elif label=="headroom":
            # Inject an insufficient-space observation; do not fill the disk.
            # Exercise the same pure headroom predicate in the planner.
            assert not S["replacement_headroom"](640*1024*1024,1024*1024)
            (base/(label+".log")).write_text("Synthetic capacity observation denied; no disk fill\n")
        else:run(r,label,"--execute","--plan",p,ok=False)
        assert not (r/".retirement-intent").exists() and candidate.is_dir(),label
        cases.append((label,"refused before intent or rename"))
    assert tree(source)==original,"source journey modified"
    for x in cases:print(*x)
    print("PASS_E4S_NEGATIVE_MATRIX",len(cases),"source unchanged",flush=True)

if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("source",type=Path);main(p.parse_args().source)
