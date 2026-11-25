#!/usr/bin/env python3
"""Host-only disposable DS cartridge retention. No Android or production delete path.

The scope is deliberately closed: freshly created licensed fixture histories,
no external provider or backup namespace. A plan alone is not permission.
Every retirement archives and verifies the complete preceding private tree
under the same POSIX record lock. Incomplete intent blocks further retirement.
"""
import argparse
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import signal
import stat
import struct
import shutil
import tarfile
import time
import uuid

REPO = Path(__file__).resolve().parents[1]
OWNED = REPO / "app/build/p4-e4s"
prior = runpy.run_path(str(REPO / "scripts/p4-e4i-retention-plan.py"))
snapshot, regular, children, exact, record, sha = (prior[k] for k in
    ("snapshot","regular","children","exact","record","sha"))
verify = runpy.run_path(str(REPO/"tests/roms/verify-p4-e4p-evidence.py"))
pair = verify["pair"]
ROMS = {verify["ROM"], "208b0e263da0c6820175b871c39bdcb2e331390cf5725a821218b8f0d03d1a02", "e20554ef3117ea774d0f572148837637716d1c4af49b0f4b3c8ca17007c20a67"}
CORE = verify["CORES"]["x86_64"]
MAX_OBJECTS=50000
MIB=1024*1024
# Deliberately small experimental defaults, not a product setting.
HEADROOM=69*MIB
NAMES={"checkpoints","historical-branches","active-timelines","nds-native-saves",
       "session-receipts","nds-core-data","nds-system","E4K_STORAGE.lock"}
PCM=("format status id generation kind console rom_sha256 core_id core_git_revision "
     "core_frontend_git_revision core_binary_sha256 abi libretro_api machine_length machine_sha256 "
     "native_length native_sha256 branch_id session_run_token native_generation session_id capture_frame state_format").split()
HBR=("format status branch_id checkpoint_id console rom_sha256 core_id core_git_revision "
     "core_frontend_git_revision core_binary_sha256 abi libretro_api machine_length machine_sha256 native_length native_sha256").split()
SEL=("format status transaction_id console rom_sha256 core_id core_revision core_frontend_revision "
     "core_binary_sha256 abi libretro_api timeline branch_id source_checkpoint_id native_generation "
     "native_sha256 coherent_checkpoint_id coherent_native_generation coherent_native_sha256 selector_generation").split()

class Refusal(Exception):pass

def need(ok, why):
    if not ok:raise Refusal(why)

def uid(s):
    try:return str(uuid.UUID(s))==s
    except (ValueError,AttributeError):return False

def identity(f, device=False):
    abi="arm64-v8a" if device else "x86_64"
    need(f["rom_sha256"] in ROMS and f["console"]=="ds" and f["abi"]==abi
         and f["core_binary_sha256"]==verify["CORES"][abi] and f["core_id"]=="melonds-libretro-ds"
         and f["libretro_api"]=="1" and f.get("core_git_revision",f.get("core_revision"))=="16f127dbb587a73371827ce79689c5d237c4b59b"
         and f.get("core_frontend_git_revision",f.get("core_frontend_revision"))=="f394adbacb5722ee97c1b37c8064da9a25818310",
         "unsupported fixture identity")
    return f["rom_sha256"]

def bounded_manifest(p, keys, checksum, header=None):
    regular(p);need(0<p.stat().st_size<=4096,"manifest bounds")
    raw=p.read_bytes()
    lines=raw.splitlines(keepends=True)
    need(lines[-1]==checksum.encode()+b"="+sha(b"".join(lines[:-1])).encode()+b"\n","manifest digest")
    if header:
        need(lines[0]==header.encode()+b"\n","manifest header");lines=lines[1:]
    d={}
    for line in lines[:-1]:
        k,v=line.decode("ascii").rstrip("\n").split("=",1)
        need(k not in d and v and "\r" not in v,"manifest fields");d[k]=v
    need(set(d)==set(keys),"unknown manifest fields")
    return d

def digest(p):
    with p.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()

def tree(root):
    # lstat, never follow links; record allocation and actual file content.
    out={}
    for base,dirs,files in os.walk(root,followlinks=False):
        for p in [Path(base),*(Path(base)/n for n in files)]:
            s=p.lstat(); rel=str(p.relative_to(root))
            need(len(out)<MAX_OBJECTS and len(Path(rel).parts)<=32,"inventory bounded")
            need(stat.S_ISDIR(s.st_mode) or (stat.S_ISREG(s.st_mode) and s.st_nlink==1),"linked or unknown object "+rel)
            out[rel]={"type":"dir" if stat.S_ISDIR(s.st_mode) else "file",
                      "blocks":s.st_blocks*512,"size":s.st_size,"ino":s.st_ino,"dev":s.st_dev,
                      "mtime":s.st_mtime_ns,"ctime":s.st_ctime_ns,
                      "sha":None if stat.S_ISDIR(s.st_mode) else digest(p)}
        for n in dirs:need(not (Path(base)/n).is_symlink(),"linked directory")
    return out

def content(t):return {k:(v["type"],v["size"] if v["type"]=="file" else None,v["sha"]) for k,v in t.items()}
def fingerprint(t):return sha(json.dumps(t,sort_keys=True,separators=(",",":")).encode())

def sync(p):
    fd=os.open(p,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
    try:os.fsync(fd)
    finally:os.close(fd)

def publish(p,data):
    fd=os.open(p,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600)
    with os.fdopen(fd,"wb") as f:
        f.write(json.dumps(data,sort_keys=True,indent=2).encode()+b"\n");f.flush();os.fsync(f.fileno())
    sync(p.parent)

def scope(root):
    root=Path(os.path.abspath(root))
    need(root.parent.parent==OWNED and root.name=="files" and root.parent.name.startswith("journey-") and uid(root.parent.name[8:]),"outside fresh disposable scope")
    for p in [root,*root.parents]:need(not p.is_symlink(),"linked scope")
    marker=root.parent/"E4S_OWNED"
    regular(marker)
    need(marker.read_text()==root.parent.name+"\n","missing disposable ownership marker")
    return root

@contextlib.contextmanager
def lease(root):
    path=root/"E4K_STORAGE.lock";s=regular(path);need(s.st_size==0,"lock contents")
    fd=os.open(path,os.O_RDWR|os.O_NOFOLLOW)
    try:
        fcntl.lockf(fd,fcntl.LOCK_EX|fcntl.LOCK_NB)
        st=os.fstat(fd);need((st.st_dev,st.st_ino)==(s.st_dev,s.st_ino),"lock changed")
        yield
    finally:os.close(fd)

def journal(directory):
    need(directory.is_dir(),"missing journal")
    result={}
    for p in sorted(directory.iterdir()):
        regular(p)
        m=re.fullmatch(r"([0-9a-f]{64})\.(0\.sav|1\.sav|history)",p.name)
        need(m and m[1] in ROMS,"unknown native journal object")
        rom=m[1];raw=p.read_bytes();r=result.setdefault(rom,{})
        if m[2]=="history":
            need(len(raw)==72 and raw[:8]==b"PLHR\x00\x00\x00\x01" and raw[8:40].hex()==rom and raw[40:].hex()==sha(raw[:40]),"invalid history")
            r["history"]=True
        else:
            need(84<len(raw)<=84+MIB,"invalid native length")
            magic,v,g,n=struct.unpack_from(">IIQI",raw)
            need(magic==0x504c5356 and v==1 and g>0 and n==len(raw)-84 and raw[20:52].hex()==rom and raw[52:84].hex()==sha(raw[84:]),"invalid native payload")
            need(g not in r,"duplicate native generation")
            r[g]=raw[52:84].hex()
    for rom,r in result.items():
        need(r.pop("history",False) and r,"missing native authority")
        gs=sorted(r);need((len(gs)==1 and gs[0]==1) or (len(gs)==2 and gs[1]==gs[0]+1),"native journal gap")
    return result

def inspect(root, count, rom_bytes, global_bytes, pins, replacement=None, *, resolving=False, device=False, allocation=None):
    start=time.monotonic_ns();t=tree(root)
    need(children(root)<=(NAMES | ({".retirement-intent"} if resolving else set()) | ({"e4-only","e4m-runtime-evidence.log"} if device else set())),"unknown namespace (backups/promotions/legacy/SAF or retirement evidence)")
    need({"checkpoints","active-timelines","nds-native-saves","session-receipts"}<=children(root),"missing authority namespace")
    # Known system/core data is limited to the frozen fixture-generated wifi file.
    for p in t:
        if any(p==x or p.startswith(x+"/") for x in ("nds-system","nds-core-data")):
            need(p.split("/")[-1] in ("nds-system","nds-core-data","melonDS DS","wfcsettings.bin"),"unknown core data")
    if device:
        need(allocation is not None and not children(root/"e4-only"),"unknown SD namespace")
        # The log is not a save authority. It is archived, but may grow during gameplay.
        need(set(allocation)==set(t)-{"e4m-runtime-evidence.log"},"allocation inventory mismatch")
    def blocks(k):return allocation[k] if device else t[k]["blocks"]
    native=journal(root/"nds-native-saves")
    slots={};edges=[];protected={}
    def pin(i,why):
        need(i in slots,"missing checkpoint dependency "+i)
        protected.setdefault(i,[]).append(why)
    for p in sorted((root/"checkpoints").iterdir()):
        need(p.name.startswith("slot-") and uid(p.name[5:]),"pending/damaged/unclassified checkpoint")
        need(p.is_dir() and not p.is_symlink(),"checkpoint directory")
        names=children(p);need(names in ({"manifest.pcm","machine.bin","native.bin"},{"manifest.pcm","machine.bin","native.bin","replay.ok"}),"unknown checkpoint content")
        f=bounded_manifest(p/"manifest.pcm",PCM,"manifest_sha256");rom=identity(f,device)
        need(f["format"]=="2" and f["status"]=="committed" and f["branch_id"]=="canonical" and f["state_format"]=="MELN-14.0-DS-cartridge" and f["id"]==p.name[5:] and uid(f["session_id"]) and f["kind"] in ("auto","manual"),"legacy or invalid checkpoint")
        need(0<int(f["machine_length"])<=64*MIB and 0<int(f["native_length"])<=MIB and min(int(f[k]) for k in ("generation","native_generation","session_run_token","capture_frame"))>0,"invalid geometry")
        need((p/"machine.bin").stat().st_size==int(f["machine_length"]) and (p/"native.bin").stat().st_size==int(f["native_length"]),"wrong blob length")
        n,m,ram,config=pair(p,f);need(config==0,"not ordinary DS state")
        prefix="checkpoints/"+p.name
        slots[f["id"]]={**f,"allocated":sum(blocks(k) for k in t if k==prefix or k.startswith(prefix+"/")),"ram_sha":ram}
        if f["kind"]=="manual":pin(f["id"],"manual")
        if "replay.ok" in names:
            body="|".join(("PLUMP_REPLAY_1",f["id"],f["core_binary_sha256"],m,n))
            need((p/"replay.ok").read_text()==body+"|"+sha(body.encode())+"\n","damaged replay receipt")
            pin(f["id"],"replay receipt")
    branches={}
    if (root/"historical-branches").exists():
        for p in sorted((root/"historical-branches").iterdir()):
            need(p.name.startswith("branch-") and uid(p.name[7:]),"pending/unresolved branch")
            need(children(p)=={"manifest.hbr","machine.bin","native.bin","journal","system","core-data"},"unknown branch contents")
            f=bounded_manifest(p/"manifest.hbr",HBR,"manifest_sha256");rom=identity(f,device)
            need(f["format"]=="1" and f["status"]=="committed" and f["branch_id"]==p.name[7:],"invalid branch identity")
            need(0<int(f["machine_length"])<=64*MIB and 0<int(f["native_length"])<=MIB,"branch geometry")
            need((p/"machine.bin").stat().st_size==int(f["machine_length"]) and (p/"native.bin").stat().st_size==int(f["native_length"]),"branch size")
            n,m,ram,config=pair(p,f);need(config==0,"invalid branch config")
            src=f["checkpoint_id"];pin(src,"historical source "+p.name)
            need(slots[src]["rom_sha256"]==rom and slots[src]["machine_sha256"]==m and slots[src]["native_sha256"]==n,"branch source pair mismatch")
            j=journal(p/"journal");need(set(j)=={rom},"branch native identity")
            for k in t:
                if k.startswith("historical-branches/"+p.name+"/") and ("/system/" in k or "/core-data/" in k):
                    need(k.split("/")[-1] in ("melonDS DS","wfcsettings.bin"),"unknown branch core data")
            branches[f["branch_id"]]=(rom,j[rom],src)
            edges.append([p.name,src,"source checkpoint (required by openCoherent)"])
    selectors={}
    for p in sorted((root/"active-timelines").iterdir()):
        f=bounded_manifest(p,SEL,"selector_sha256","PLUMP_ACTIVE_TIMELINE");rom=identity(f,device)
        need(p.name in (f"ds-{rom}.0.timeline",f"ds-{rom}.1.timeline") and f["format"]=="1" and uid(f["transaction_id"]) and f["status"] in ("COMMITTED","PREPARED"),"unresolved selector")
        selectors.setdefault(rom,[]).append(f)
        for k in ("source_checkpoint_id","coherent_checkpoint_id"):
            if f[k]!="-":
                pin(f[k],"selector "+p.name+" "+k)
                need(slots[f[k]]["rom_sha256"]==rom,"cross-ROM selector")
                edges.append([p.name,f[k],k])
        if f["coherent_checkpoint_id"]!="-":
            co=slots[f["coherent_checkpoint_id"]]
            need((int(co["native_generation"]),co["native_sha256"])==(int(f["coherent_native_generation"]),f["coherent_native_sha256"]),"selector coherent dependency mismatch")
        if f["timeline"]=="CANONICAL":
            need(f["branch_id"]==f["source_checkpoint_id"]=="-","canonical selector branch")
            j=native.get(rom,{})
        else:
            need(f["timeline"]=="BRANCH" and f["branch_id"] in branches,"missing branch selector")
            br=branches[f["branch_id"]];need(br[0]==rom and br[2]==f["source_checkpoint_id"],"branch selector mismatch");j=br[1]
        g=int(f["native_generation"])
        need(g>0 and j.get(g)==f["native_sha256"],"selector native generation missing")
        edges.append([p.name,"native:"+rom+":"+str(g),"native authority"])
    current={}
    for rom,ss in selectors.items():
        ss.sort(key=lambda f:int(f["selector_generation"]))
        need(len(ss)==2 and ss[-1]["status"]=="COMMITTED" and ss[-2]["status"]=="PREPARED" and ss[-1]["transaction_id"]==ss[-2]["transaction_id"] and int(ss[-1]["selector_generation"])==int(ss[-2]["selector_generation"])+1,"selector slots unresolved")
        need(all(ss[-1][k]==ss[-2][k] for k in SEL if k not in ("status","selector_generation")),"selector transaction mismatch")
        f=ss[-1];need(f["timeline"]=="CANONICAL" and int(f["native_generation"])==max(native[rom]),"noncanonical latest authority")
        current[rom]=(int(f["native_generation"]),f["native_sha256"])
    need(set(current)==set(native),"missing selector")
    receipts={}
    for p in sorted((root/"session-receipts").iterdir()):
        regular(p);raw=p.read_text().strip();body,h=raw.rsplit("|",1)
        magic,version,console,rom,state,g=body.split("|")
        need(sha(body.encode())==h and (magic,version,console)==("PLUMP_SESSION_RECEIPT","1","DS") and rom in current and p.name in (f"ds-{rom}.0",f"ds-{rom}.1") and state in ("RUNNING","PAUSED","CLOSED") and int(g)>0,"unknown receipt")
        receipts.setdefault(rom,[]).append((int(g),state))
    need(set(receipts)==set(current),"missing receipt")
    for rom,rr in receipts.items():
        need(len(rr)==2 and sorted(rr)[1][0]==sorted(rr)[0][0]+1,"receipt slots unresolved")
    for i in pins:pin(i,"explicit live resume pin")
    for rom in current:
        rs=sorted((r for r in slots.values() if r["rom_sha256"]==rom),key=lambda r:(int(r["generation"]),r["id"]),reverse=True)
        eligible=[r for r in rs if (int(r["native_generation"]),r["native_sha256"])==current[rom]]
        need(eligible,"no exact-resume recovery candidate")
        for r in eligible[:2]:pin(r["id"],"latest/earlier exact native recovery")
        for r in rs[:2]:pin(r["id"],"latest/earlier structural recovery")
        # Preserve the newest representative of every captured native generation
        # and digest, even after the two-slot native journal has advanced.
        # Matches the independent conservative device guard.
        seen_native=set()
        for r in rs:
            key=(int(r["native_generation"]),r["native_sha256"])
            if key not in seen_native:
                seen_native.add(key)
                pin(r["id"],"captured native generation representative")
    if replacement:
        pin(replacement,"durable replacement")
        r=slots[replacement];need(r["kind"]=="auto" and (int(r["native_generation"]),r["native_sha256"])==current[r["rom_sha256"]],"replacement not exact")
        need(sum(1 for x in slots.values() if x["rom_sha256"]==r["rom_sha256"] and (int(x["native_generation"]),x["native_sha256"])==current[r["rom_sha256"]])>=2,"no earlier exact recovery")
        need(any(x["rom_sha256"]==r["rom_sha256"] and x["id"]!=replacement and
                 (int(x["native_generation"]),x["native_sha256"])==current[r["rom_sha256"]] and
                 "replay receipt" in protected.get(x["id"],[]) for x in slots.values()),
             "no earlier independently replayed exact recovery")
    for i,r in slots.items():
        r["protection"]=sorted(set(protected.get(i,[])))
        r["eligible"]=r["kind"]=="auto" and not r["protection"]
        for why in r["protection"]:edges.append([why,i,"protected"])
    autos=[r for r in slots.values() if r["kind"]=="auto"]
    ordered=sorted(autos,key=lambda r:(int(r["generation"]),r["id"]))
    selected=[];remaining=list(ordered)
    # Global pressure cannot silently delete another ROM for a replacement in this ROM.
    for r in ordered:
        same=[x for x in remaining if x["rom_sha256"]==r["rom_sha256"]]
        over=len(same)>count or sum(x["allocated"] for x in same)>rom_bytes or sum(x["allocated"] for x in remaining)>global_bytes
        if over and r["eligible"] and (replacement is None or r["rom_sha256"]==slots[replacement]["rom_sha256"]):
            selected.append(r["id"]);remaining.remove(r)
    after_ok=all(sum(x["rom_sha256"]==rom for x in remaining)<=count and sum(x["allocated"] for x in remaining if x["rom_sha256"]==rom)<=rom_bytes for rom in current) and sum(x["allocated"] for x in remaining)<=global_bytes
    need(tree(root)==t,"namespace changed during inspection")
    return {"fingerprint":fingerprint(t),"slots":slots,"edges":edges,"native":{rom:{str(g):h for g,h in j.items()} for rom,j in native.items()},
            "receipts":receipts,"replacement":replacement,"count":count,"rom_bytes":rom_bytes,"global_bytes":global_bytes,"pins":sorted(pins),
            "selected":selected,"budget_satisfied":after_ok,"allocated":sum(blocks(k) for k in t if k!="e4m-runtime-evidence.log"),
            "expected_reclaimable":sum(slots[i]["allocated"] for i in selected),"inventory_ms":(time.monotonic_ns()-start)/1e6,
            "protected_namespaces":sorted(children(root)-{"checkpoints"}),"scope":"archived disposable device fixtures; independent allocation snapshot" if device else "fresh host fixtures only; no SAF or backup namespace"}

def archive(root,tx,expected):
    dest=tx/"before.tar.gz"
    with tarfile.open(dest,"x:gz",compresslevel=1) as tar:tar.add(root,arcname="files",recursive=True)
    with dest.open("rb") as f:os.fsync(f.fileno())
    sync(tx)
    # Independent tar traversal; compare every directory and every file digest.
    actual={}
    with tarfile.open(dest,"r:gz") as tar:
        for m in tar:
            rel=str(Path(m.name).relative_to("files"))
            need(rel not in actual and (m.isdir() or m.isreg()),"archive unexpected object")
            actual[rel]=("dir",None,None) if m.isdir() else ("file",m.size,hashlib.file_digest(tar.extractfile(m),"sha256").hexdigest())
    need(actual==content(expected),"complete archive mismatch")
    return digest(dest)

def cut(at,point):
    if at==point:
        print("SIGKILL "+point,flush=True);os.kill(os.getpid(),signal.SIGKILL)

def retire(root,plan,at):
    need(plan["replacement"] and plan["selected"] and plan["budget_satisfied"],"no dependency-closed replacement plan")
    # One retirement per transaction; replan after each.
    i=plan["selected"][0];r=plan["slots"][i];src=root/"checkpoints"/("slot-"+i)
    repl=plan["replacement"];need(i!=repl,"replacement selected")
    fresh=inspect(root,plan["count"],plan["rom_bytes"],plan["global_bytes"],plan["pins"],repl)
    need(json.dumps({k:v for k,v in fresh.items() if k!="inventory_ms"},sort_keys=True)==json.dumps({k:v for k,v in plan.items() if k!="inventory_ms"},sort_keys=True),"stale plan")
    plan=fresh
    need(plan["budget_satisfied"],"budget cannot be met")
    before=tree(root);need(fingerprint(before)==plan["fingerprint"],"plan changed")
    tx=Path(root.parent/"retirement-evidence"/("tx-"+str(uuid.uuid4())))
    tx.parent.mkdir(exist_ok=True)
    need(tx.parent.is_dir() and not tx.parent.is_symlink(),"untrusted archive parent")
    tx.mkdir();sync(tx.parent)
    archive_sha=archive(root,tx,before)
    publish(tx/"inventory.json",before)
    publish(tx/"plan.json",plan)
    need(tree(root)==before,"archive boundary changed")
    # Intent in owned namespace prevents further retirement if interrupted.
    intent=root/".retirement-intent"
    publish(intent,{"candidate":i,"replacement":repl,"archive_sha256":archive_sha,"transaction":tx.name,
                    "before":plan["fingerprint"]})
    cut(at,"intent")
    # Revalidate full snapshot, ignoring only the new intent and root timestamps.
    now=tree(root);need({k:v for k,v in now.items() if k not in (".",".retirement-intent")}=={k:v for k,v in before.items() if k!="."},"changed dependency before retirement")
    tomb=root/"checkpoints"/(".retired-"+i)
    need(not tomb.exists(),"retirement tombstone exists")
    os.rename(src,tomb);sync(tomb.parent)
    cut(at,"rename")
    # Revalidate every surviving file; no deletion on unclassified tree.
    after=tree(root)
    for k,v in before.items():
        if k in (".","checkpoints"):continue
        key=k.replace("checkpoints/slot-"+i,"checkpoints/.retired-"+i,1) if k=="checkpoints/slot-"+i or k.startswith("checkpoints/slot-"+i+"/") else k
        # rename changes directory ctime only
        need(key in after and (content({key:after[key]})[key]==content({k:v})[k]),"survivor or tombstone changed")
    need(children(tomb)=={"manifest.pcm","machine.bin","native.bin"},"retirement target changed")
    for n in ("machine.bin","native.bin","manifest.pcm"):
        p=tomb/n;regular(p)
        need(digest(p)==before["checkpoints/slot-"+i+"/"+n]["sha"],"retirement file changed")
        p.unlink();sync(tomb)
        cut(at,"unlink-"+n)
    tomb.rmdir();sync(tomb.parent)
    cut(at,"cleanup")
    # Remove only this exact intent, then re-audit surviving authority.
    # Receipt lives outside private namespace, archive remains permanently.
    end=inspect(root,plan["count"],plan["rom_bytes"],plan["global_bytes"],plan["pins"],repl,resolving=True)
    actual=plan["allocated"]-end["allocated"] # conservative: includes the still-live intent
    publish(tx/"result.json",{"candidate":i,"replacement":repl,"archive_sha256":archive_sha,
                             "allocated_before":plan["allocated"],"allocated_after":end["allocated"],"actual_reclaimed":actual,
                             "intent_still_counted":True})
    intent.unlink();sync(root)
    return {"retired":i,"actual_reclaimed":actual,"after":end["allocated"],"archive":str(tx)}

def recover(root):
    intent=root/".retirement-intent";regular(intent)
    data=json.loads(intent.read_text());i=data["candidate"]
    need(uid(i) and data["transaction"].startswith("tx-") and uid(data["transaction"][3:]),"bad retirement identity")
    tx=root.parent/"retirement-evidence"/data["transaction"]
    need(not tx.is_symlink() and not tx.parent.is_symlink(),"linked archive")
    arc=tx/"before.tar.gz";regular(arc)
    need(digest(arc)==data["archive_sha256"],"archive digest mismatch")
    plan=json.loads((tx/"plan.json").read_text());need(plan["fingerprint"]==data["before"] and i in plan["selected"],"intent-plan mismatch")
    # Verify the entire archive independently before restoring anything.
    expected={}
    with tarfile.open(arc,"r:gz") as t:
        for m in t:
            rel=str(Path(m.name).relative_to("files"))
            need(rel not in expected and (m.isdir() or m.isreg()) and ".." not in Path(rel).parts,"unexpected archive object")
            expected[rel]=("dir",None,None) if m.isdir() else ("file",m.size,hashlib.file_digest(t.extractfile(m),"sha256").hexdigest())
    need(expected==content(json.loads((tx/"inventory.json").read_text())),"archive inventory mismatch")
    live=content(tree(root));prefix="checkpoints/slot-"+i
    for k,v in expected.items():
        if k==prefix or k.startswith(prefix+"/"):continue
        need(live.get(k)==v,"surviving authority changed: "+k)
    slot=root/prefix
    if slot.exists():
        for k,v in expected.items():
            if k==prefix or k.startswith(prefix+"/"):need(live.get(k)==v,"original slot damaged")
        print("Original slot intact; intent preserved for review")
        return
    stage=root/"checkpoints"/(".recovery-"+str(uuid.uuid4()))
    stage.mkdir();sync(stage.parent)
    with tarfile.open(arc,"r:gz") as t:
        for n in ("manifest.pcm","machine.bin","native.bin"):
            m=t.getmember("files/"+prefix+"/"+n)
            need(m.isreg(),"nonregular archive member")
            with (stage/n).open("xb") as out:
                shutil.copyfileobj(t.extractfile(m),out);out.flush();os.fsync(out.fileno())
            need(digest(stage/n)==expected[prefix+"/"+n][2],"restored bytes mismatch")
    sync(stage)
    f=bounded_manifest(stage/"manifest.pcm",PCM,"manifest_sha256")
    need(f["id"]==i,"restore identity");pair(stage,f)
    need(not slot.exists(),"original slot reappeared")
    os.rename(stage,slot);sync(slot.parent)
    print("Restored archived original slot "+i+"; intent and tombstone preserved for review; retirement remains blocked")

def replacement_headroom(allocated, available):
    return available>=HEADROOM and allocated+HEADROOM<=640*MIB

def main():
    a=argparse.ArgumentParser();a.add_argument("root",type=Path);a.add_argument("--count",type=int,default=6)
    a.add_argument("--rom-bytes",type=int,default=112*MIB);a.add_argument("--global-bytes",type=int,default=224*MIB)
    a.add_argument("--pin",action="append",default=[]);a.add_argument("--replacement")
    a.add_argument("--plan",type=Path);a.add_argument("--execute",action="store_true")
    a.add_argument("--cut",choices=["intent","rename","unlink-machine.bin","unlink-native.bin","unlink-manifest.pcm","cleanup"])
    a.add_argument("--admit-rom",choices=sorted(ROMS))
    a.add_argument("--recover",action="store_true")
    args=a.parse_args();root=scope(args.root)
    need(args.count>=3 and args.rom_bytes>0 and args.global_bytes>0,"bad policy")
    with lease(root):
        if args.recover:
            recover(root);return
        if args.execute:
            need(args.plan is not None and args.plan.parent==root.parent and args.plan.name.startswith("plan-"),"owned plan required")
            regular(args.plan);p=json.loads(args.plan.read_text());need(sorted(args.pin)==p["pins"],"live pins changed")
            result=retire(root,p,args.cut);print(json.dumps(result,sort_keys=True));return
        p=inspect(root,args.count,args.rom_bytes,args.global_bytes,args.pin,args.replacement)
        if args.admit_rom:
            fs=os.statvfs(root)
            need(replacement_headroom(p["allocated"],fs.f_bavail*fs.f_frsize),"replacement headroom insufficient")
            rs=[r for r in p["slots"].values() if r["kind"]=="auto" and r["rom_sha256"]==args.admit_rom]
            if len(rs)>=args.count:
                need(any(r["eligible"] for r in rs),"no proven retirement candidate before replacement")
        if args.plan:
            need(args.plan.parent==root.parent and args.plan.name.startswith("plan-"),"owned fresh plan required")
            publish(args.plan,p)
        print(json.dumps(p,sort_keys=True))

if __name__=="__main__":main()
