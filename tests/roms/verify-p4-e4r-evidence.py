#!/usr/bin/env python3
"""Independent, read-only audit of E4R owned fixture authorities and pair dependencies.
The damaged original, if present, is supplied explicitly; pending pairs are
validated as evidence, never counted as published checkpoints."""
import argparse
import collections
import json
import runpy
from pathlib import Path

base = runpy.run_path(str(Path(__file__).with_name("verify-p4-e4p-evidence.py")))
sha, manifest, pair = (base[k] for k in ("sha", "manifest", "pair"))
ALPHA, A, B, C, CORES = (base[k] for k in ("ROM", "A", "B", "C", "CORES"))
AUDIO = "e20554ef3117ea774d0f572148837637716d1c4af49b0f4b3c8ca17007c20a67"
journal_source = runpy.run_path(str(Path(__file__).with_name("verify-p4-e4q-evidence.py")))
journal = journal_source["journal"]


def identity(f):
    assert f["rom_sha256"] in (ALPHA, AUDIO)
    assert (f["console"], f["core_id"], f["libretro_api"]) == ("ds", "melonds-libretro-ds", "1")
    assert f["core_binary_sha256"] == CORES[f["abi"]]
    assert f.get("core_git_revision", f.get("core_revision")) == "16f127dbb587a73371827ce79689c5d237c4b59b"
    assert f.get("core_frontend_git_revision", f.get("core_frontend_revision")) == "f394adbacb5722ee97c1b37c8064da9a25818310"


def verify(files, device, damaged_id, original):
    canon = {rom: journal(files / "nds-native-saves", rom) for rom in (ALPHA, AUDIO)}
    assert canon[AUDIO] == {1: A, 2: B}
    assert canon[ALPHA] == ({1: A, 2: B} if device else {1: A})
    slots, pending, damaged, branches = {}, [], [], {}
    for path in sorted((files / "checkpoints").iterdir()):
        if not path.is_dir():
            continue
        f = manifest(path / "manifest.pcm", "manifest_sha256")
        identity(f)
        assert f["format"] == "2" and f["status"] == "committed"
        assert f["branch_id"] == "canonical" and f["kind"] in ("auto", "manual")
        assert f["state_format"] == "MELN-14.0-DS-cartridge"
        assert int(f["session_run_token"]) > 0 and int(f["capture_frame"]) > 0
        assert f["session_id"]
        if f["id"] == damaged_id:
            assert path.name == "slot-" + damaged_id and original is not None
            before=original.read_bytes()
            assert sha(before)==f["machine_sha256"]
            raw=(path/"machine.bin").read_bytes()
            assert raw==b"\x00"+before[1:] and raw!=before
            assert sha((path/"native.bin").read_bytes())==f["native_sha256"]
            damaged.append(f["id"])
            print("DAMAGED",f["id"],sha(raw),"original",sha(before))
            continue
        n,m,ram,config=pair(path,f)
        replay=path/"replay.ok"
        if replay.exists():
            body="|".join(("PLUMP_REPLAY_1",f["id"],f["core_binary_sha256"],m,n))
            assert replay.read_text()==body+"|"+sha(body.encode())+"\n"
        r=dict(id=f["id"],rom=f["rom_sha256"],generation=int(f["generation"]),
               native_generation=int(f["native_generation"]),native_sha=n,machine_sha=m,ram_sha=ram,
               frame=int(f["capture_frame"]),kind=f["kind"],replay=replay.exists(),session=f["session_id"],
               run=int(f["session_run_token"]))
        if path.name.startswith(".pending-"):
            assert path.name==".pending-"+f["id"]
            pending.append(r)
            print("UNPUBLISHED",json.dumps(r,sort_keys=True))
        else:
            assert path.name=="slot-"+f["id"] and f["id"] not in slots
            slots[f["id"]]=r
            print("CHECKPOINT",json.dumps(r,sort_keys=True))
    assert len(damaged)==(1 if damaged_id else 0)
    assert len(pending)>=1 if device else not pending
    for path in sorted((files/"historical-branches").glob("branch-*")):
        f=manifest(path/"manifest.hbr","manifest_sha256");identity(f)
        n,m,ram,_=pair(path,f);source=slots[f["checkpoint_id"]]
        assert (n,m,ram)==(source["native_sha"],source["machine_sha"],source["ram_sha"])
        assert f["status"]=="committed" and path.name=="branch-"+f["branch_id"]
        records=journal(path/"journal",f["rom_sha256"])
        assert records=={1:A,2:C}
        branches[f["branch_id"]]=records
        print("DEPENDENCY",f["branch_id"],"source",source["id"],"journal",records)
    assert len(branches)==1
    selectors=collections.defaultdict(list)
    for path in (files/"active-timelines").glob("*.timeline"):
        f=manifest(path,"selector_sha256");identity(f)
        selectors[f["rom_sha256"]].append(f)
    assert set(selectors)=={ALPHA,AUDIO}
    for rom,records in selectors.items():
        f=max(records,key=lambda x:int(x["selector_generation"]))
        assert f["status"]=="COMMITTED" and f["timeline"]=="CANONICAL"
        assert (int(f["native_generation"]),f["native_sha256"])==max(canon[rom].items())
        print("LATEST_SELECTOR",rom,f["timeline"],f["selector_generation"],f["native_generation"],f["native_sha256"])
        if f["coherent_checkpoint_id"]!="-":
            assert f["coherent_checkpoint_id"] in slots
            print("SELECTOR_DEPENDENCY",f["coherent_checkpoint_id"])
        eligible=sorted((r for r in slots.values() if r["rom"]==rom and
                         (r["native_generation"],r["native_sha"])==max(canon[rom].items())),
                        key=lambda r:r["generation"],reverse=True)
        assert eligible
        print("EXACT_CANONICAL_CANDIDATES",rom,[r["id"] for r in eligible])
    receipts=collections.defaultdict(list)
    for path in (files/"session-receipts").iterdir():
        if not path.is_file():continue
        body,digest=path.read_text().strip().rsplit("|",1)
        assert sha(body.encode())==digest
        magic,version,console,rom,state,generation=body.split("|")
        assert (magic,version,console)==("PLUMP_SESSION_RECEIPT","1","DS") and rom in canon
        receipts[rom].append((int(generation),state))
    assert set(receipts)=={ALPHA,AUDIO}
    for rom,r in receipts.items():
        assert max(r)[1]=="CLOSED"
        print("LATEST_RECEIPT",rom,max(r))
    print("COUNTS",len(slots),"valid",len(pending),"pending",len(damaged),"damaged",
          sum(r["replay"] for r in slots.values()),"replayed",
          collections.Counter(r["rom"] for r in slots.values()))
    print("PASS_INDEPENDENT_E4R_AUTHORITY_AUDIT")


if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("files",type=Path);p.add_argument("--device",action="store_true")
    p.add_argument("--damaged-id");p.add_argument("--original",type=Path)
    a=p.parse_args();verify(a.files,a.device,a.damaged_id,a.original)
