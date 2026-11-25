#!/usr/bin/env python3
"""Independent read-only verification of the E4S disposable physical cut.
Project a copy of surviving published objects for the closed-graph verifier;
never edit the archived original or remove unresolved retirement evidence.
"""
import argparse
import hashlib
import json
import runpy
import shutil
from pathlib import Path

root=Path(__file__).resolve().parents[2]
S=runpy.run_path(str(root/"scripts/p4-e4s-retention.py"))
V=runpy.run_path(str(root/"tests/roms/verify-p4-e4p-evidence.py"))
A,B,C=(V[k] for k in ("A","B","C"))
alpha=V["ROM"];audio="e20554ef3117ea774d0f572148837637716d1c4af49b0f4b3c8ca17007c20a67"
need=S["need"]

def main(evidence,projection):
    private=evidence/"extracted";files=private/"files"
    intent=json.loads((files/".retirement-intent").read_text())
    need(intent==json.loads((evidence/"physical-cut-intent.json").read_text()),"intent changed")
    id=intent["candidate"];tomb=files/"checkpoints"/(".retired-"+id)
    tx=evidence/"controller-v2"/"requests"/intent["nonce"]
    approval=json.loads((tx/"approval.json").read_text())
    need(approval["approved"] and approval["candidate"]==id and approval["earlier"]==intent["earlier"],"intent approval mismatch")
    for filename,field in (("before.tar.gz","archive_sha256"),("plan.json","plan_sha256"),("request.json","request_sha256")):
        need(S["digest"](tx/filename)==intent[field],"retirement evidence digest")
    prior=tx/"private"/"files"/"checkpoints"/("slot-"+id)
    need(tomb.is_dir() and not tomb.is_symlink() and not (files/"checkpoints"/("slot-"+id)).exists(),"tombstone transition")
    original=S["content"](S["tree"](prior));observed=S["content"](S["tree"](tomb))
    need(set(observed)<=set(original) and all(original[k]==v for k,v in observed.items()),"tombstone content changed")
    need(not (private/"cache"/"e4s-exchange"/("result-"+intent["nonce"]+".json")).exists(),"false reclamation receipt")
    print("INTERRUPTED_TOMBSTONE",id,"surviving objects",len(observed),"prior objects",len(original))
    need(not projection.exists() and projection.parent==evidence,"projection must be fresh in owned evidence")
    def ignore(path,names):
        p=Path(path)
        if p==files:return {".retirement-intent"}
        if p==files/"checkpoints":return {tomb.name}
        return set()
    shutil.copytree(files,projection,ignore=ignore)
    alloc={}
    for l in (evidence/"private-blocks.txt").read_text().splitlines():
        n,p=l.split(" ",1);p=p.removeprefix("./")
        if p=="files":k="."
        elif p.startswith("files/"):k=p[6:]
        else:continue
        if k in (".retirement-intent","e4m-runtime-evidence.log") or k==("checkpoints/"+tomb.name) or k.startswith("checkpoints/"+tomb.name+"/"):continue
        alloc[k]=int(n)*512
    plan=S["inspect"](projection,7,140*S["MIB"],280*S["MIB"],[],device=True,allocation=alloc)
    need(set(plan["native"])=={alpha,audio},"two independent native histories")
    need(plan["native"][alpha]=={"2":A,"3":B} and plan["native"][audio]=={"1":A,"2":B},"canonical native progress")
    need(all(max(r)[1]=="CLOSED" for r in plan["receipts"].values()),"receipts not CLOSED")
    slots=plan["slots"]
    need(intent["replacement"] in slots and "replay receipt" in slots[intent["replacement"]]["protection"],"replacement not independently replayed")
    need(intent["earlier"] in slots and "replay receipt" in slots[intent["earlier"]]["protection"],"earlier exact absent")
    for rom,count in ((alpha,7),(audio,6)):
        records=[r for r in slots.values() if r["rom_sha256"]==rom]
        need(sum(r["kind"]=="auto" for r in records)==count and sum(r["kind"]=="manual" for r in records)==1,"retained counts")
        branches=[]
        for p in (projection/"historical-branches").glob("branch-*"):
            m=S["bounded_manifest"](p/"manifest.hbr",S["HBR"],"manifest_sha256")
            if m["rom_sha256"]==rom:
                need(S["journal"](p/"journal")=={rom:{1:A,2:C}},"historical C authority")
                need(m["checkpoint_id"] in slots,"source missing")
                branches.append(p.name)
        need(len(branches)==1,"branch count")
        print("ROM",rom,"autos",count,"manual",1,"branches",branches,"canonical",plan["native"][rom])
    # Every successful device retirement must be independently archive-backed
    # and absent from the final live history; interrupted one has no result.
    exchange=private/"cache"/"e4s-exchange"
    retired=[]
    for p in sorted(exchange.glob("result-*.json")):
        r=json.loads(p.read_text());nonce=r["nonce"]
        d=evidence/"controller-v2"/"requests"/nonce
        a=json.loads((d/"approval.json").read_text())
        need(a["approved"] and a["candidate"]==r["candidate"] and r["candidate"] not in slots,"retirement receipt mismatch")
        need(a["archive_sha256"]==r["archive_sha256"] and S["digest"](d/"before.tar.gz")==a["archive_sha256"],"archive missing")
        need(r["actual_reclaimed"]>0 and r["actual_reclaimed"]==r["allocated_before"]-r["allocated_after_with_intent"],"reclamation arithmetic")
        retired.append(r["candidate"])
        print("RETIRED",r["candidate"],"replacement",r["replacement"],"allocated bytes",r["actual_reclaimed"])
    need(len(retired)==len(set(retired))==6,"successful retirement count")
    S["publish"](evidence/"final-dependency-plan.json",plan)
    print("COUNTS",len(slots),"published",sum("replay receipt" in r["protection"] for r in slots.values()),"replayed",len(retired),"retired")
    print("PASS_E4S_FINAL_DEVICE_AUTHORITY")

if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("evidence",type=Path);p.add_argument("projection",type=Path)
    a=p.parse_args();main(a.evidence,a.projection)
