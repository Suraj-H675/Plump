#!/usr/bin/env python3
"""Host-only, read-only feasibility audit of a fresh E4I-owned game tree.

No runtime integration, deletion, migration or authority publication. The
plan is evidence, not authorization. Existing Java store/backup formats
are inspected independently; all cooperating branch locks are held together.
"""
import argparse
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import uuid

REPO = Path(__file__).resolve().parents[1]
OWNED = REPO / "app/build/p4-e4i"
IMAGE = "melonDS DS/dldi_sd_card.bin"
SIZE = 128 * 1024 * 1024
IDENTITY = {
    "console": "ds",
    "rom_sha256": "1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588",
    "core_id": "melondsds-libretro",
    "core_revision": "16f127dbb587a73371827ce79689c5d237c4b59b",
    "core_frontend_revision": "f394adbacb5722ee97c1b37c8064da9a25818310",
    "core_binary_sha256": "55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d",
    "abi": "x86_64", "libretro_api": "1",
}
MANIFEST = ("format version status sequence generation_id console rom_sha256 core_id "
            "core_revision core_frontend_revision core_binary_sha256 abi libretro_api "
            "branch_id image_path parent_branch_id parent_generation_id checkpoint_id "
            "image_bytes image_sha256 folder_sync").split()
HEAD = "format version sequence generation_id manifest_sha256".split()
BACKUP = ("format version status backup_id created_ms console rom_sha256 core_id "
          "core_revision core_frontend_revision core_binary_sha256 abi libretro_api "
          "source_branch_id source_sequence source_generation_id source_manifest_sha256 "
          "source_head_sha256 parent_branch_id parent_generation_id checkpoint_id "
          "image_path image_bytes image_sha256").split()


class Rejected(Exception):
    pass


def require(condition, message):
    if not condition:
        raise Rejected(message)


def owned(path, scope=OWNED):
    path = Path(os.path.abspath(path))
    require(path != scope and path.is_relative_to(scope), "outside fresh owned host area")
    for entry in (path, *path.parents):
        require(not entry.is_symlink(), "linked path: " + str(entry))
    return path


def file_hash(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def is_hash(value):
    return bool(re.fullmatch("[0-9a-f]{64}", value))


def is_uuid(value):
    try:
        return str(uuid.UUID(value)) == value
    except (ValueError, AttributeError):
        return False


def pos(value):
    require(bool(re.fullmatch("[1-9][0-9]{0,18}", value)) and
            int(value) <= 2**63-1, "invalid positive integer")
    return int(value)


def record(path, keys, checksum, limit=16384):
    regular(path)
    require(0 < path.stat().st_size <= limit, "record size: " + str(path))
    raw = path.read_bytes()
    lines = raw.decode("ascii").splitlines(keepends=True)
    require(len(lines) == len(keys)+1, "record field count: " + str(path))
    data = {}
    for key, line in zip(keys, lines):
        require(line.startswith(key+"=") and line.endswith("\n"), "record field order")
        value = line[len(key)+1:-1]
        require(value and not any(c in value for c in "\r\n="), "malformed field")
        data[key] = value
    require(lines[-1] == checksum+"="+sha("".join(lines[:-1]).encode("ascii"))+"\n",
            "record checksum: " + str(path))
    return raw, data


def regular(path):
    s = path.lstat()
    require(stat.S_ISREG(s.st_mode) and s.st_nlink == 1, "not exclusive regular file: "+str(path))
    return s


def children(path):
    require(path.is_dir() and not path.is_symlink(), "not directory: "+str(path))
    return {p.name for p in path.iterdir()}


def exact(path, names):
    require(children(path) == set(names), "unexpected/missing children: "+str(path))


def snapshot(root):
    result = {}
    for base, dirs, files in os.walk(root, followlinks=False):
        for p in [Path(base), *(Path(base)/n for n in dirs+files)]:
            s = p.lstat()
            require(stat.S_ISDIR(s.st_mode) or
                    (stat.S_ISREG(s.st_mode) and s.st_nlink == 1),
                    "linked or unknown object: "+str(p))
            result[str(p.relative_to(root))] = (s.st_dev,s.st_ino,s.st_mode,s.st_size,
                                              s.st_mtime_ns,s.st_ctime_ns)
    return result


def verified_image(directory, fields):
    exact(directory/"melonDS DS", {"dldi_sd_card.bin"})
    path = directory/IMAGE
    s = regular(path)
    require(fields["image_path"] == IMAGE and fields["image_bytes"] == str(SIZE)
            and s.st_size == SIZE and is_hash(fields["image_sha256"]),
            "image geometry")
    require(file_hash(path) == fields["image_sha256"], "image SHA mismatch: "+str(path))
    checked = subprocess.run(["fsck.fat","-n",str(path)], capture_output=True, timeout=30)
    require(checked.returncode == 0, "FAT integrity failure: "+str(path))
    return s.st_blocks*512


def identity(fields, expected=IDENTITY):
    require(all(fields.get(k)==v for k,v in expected.items()), "wrong ROM/core/ABI identity")
    require(fields["checkpoint_id"] == "none", "unresolved external checkpoint dependency")


def branch_id(value):
    return value == "canonical" or is_uuid(value)


def key(branch, generation):
    return branch+":"+generation


def parent(fields):
    b,g = fields["parent_branch_id"],fields["parent_generation_id"]
    if b == g == "none":
        return None
    require(branch_id(b) and is_uuid(g), "invalid parent reference")
    return key(b,g)


def expected_head(fields, manifest_sha):
    data = ("format=PLUMP_VIRTUAL_SD_HEAD\nversion=1\nsequence="+fields["sequence"]+
            "\ngeneration_id="+fields["generation_id"]+"\nmanifest_sha256="+manifest_sha+"\n").encode()
    return sha(data+b"head_sha256="+sha(data).encode()+b"\n")


def inspect(root, pins=(), *, scope=OWNED, expected_identity=IDENTITY):
    root = owned(root, scope)
    before = snapshot(root)
    top = children(root)
    require("canonical" in top and top <= {"canonical","branches","exports"},
            "unknown game-root object or unresolved staging")
    branches = {"canonical":root/"canonical"}
    if "branches" in top:
        for name in children(root/"branches"):
            require(name.startswith("branch-") and is_uuid(name[7:]), "invalid branch name")
            branches[name[7:]] = root/"branches"/name
    generations, heads, backups = {}, {}, []
    with contextlib.ExitStack() as leases:
        # POSIX record locks interoperate with Linux Java FileChannel locks.
        # Do not create missing lock files or release individual branch leases.
        for name, path in sorted(branches.items()):
            lock = path/"ACTIVE.lock"
            require(regular(lock).st_size == 0, "unexpected lock bytes")
            fd = leases.enter_context(lock.open("r+b"))
            try:
                fcntl.lockf(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError as error:
                raise Rejected("busy writer: "+name) from error
        require(snapshot(root)==before, "namespace changed acquiring leases")
        for branch,path in sorted(branches.items()):
            entries=children(path)
            require({"generations","working","quarantine","ACTIVE.lock"} <= entries and
                    entries <= {"generations","working","quarantine","ACTIVE.lock","HEAD.0","HEAD.1"},
                    "pending/unknown branch object")
            require(not children(path/"working") and not children(path/"quarantine"),
                    "working or quarantine recovery dependency")
            items={}
            for name in sorted(children(path/"generations")):
                require(name.startswith("gen-") and is_uuid(name[4:]),"bad generation path")
                directory=path/"generations"/name
                exact(directory,{"manifest.vsd","melonDS DS"})
                raw,m=record(directory/"manifest.vsd",MANIFEST,"manifest_sha256")
                identity(m, expected_identity)
                seq=pos(m["sequence"]); gid=m["generation_id"]
                require(m["format"]=="PLUMP_VIRTUAL_SD_GENERATION" and
                        m["version"]=="1" and m["status"]=="committed" and
                        m["folder_sync"]=="disabled" and m["branch_id"]==branch and
                        gid==name[4:] and seq not in items,"manifest identity or duplicate sequence")
                ref=key(branch,gid)
                allocated=verified_image(directory,m)
                item={"fields":m,"manifest_sha256":sha(raw),"path":str(directory.relative_to(root)),
                      "allocated_bytes":allocated,"parent":parent(m),"sequence":seq}
                generations[ref]=item; items[seq]=ref
            require(items and sorted(items)==list(range(1,len(items)+1)), "missing generation/sequence")
            n=len(items)
            slot_sequences=set()
            for slot in (0,1):
                name="HEAD."+str(slot)
                if name not in entries: continue
                raw,h=record(path/name,HEAD,"head_sha256")
                seq=pos(h["sequence"]); ref=key(branch,h["generation_id"])
                require(h["format"]=="PLUMP_VIRTUAL_SD_HEAD" and h["version"]=="1" and
                        seq%2==slot and items.get(seq)==ref and
                        generations[ref]["manifest_sha256"]==h["manifest_sha256"],"HEAD mismatch")
                heads[ref]=sha(raw); slot_sequences.add(seq)
            require(slot_sequences==({1} if n==1 else {n-1,n}),"missing or inconsistent HEAD slots")
            for seq,ref in items.items():
                p=generations[ref]["parent"]
                if seq>1:
                    require(p==items[seq-1],"same-branch parent mismatch")
                elif branch=="canonical":
                    require(p is None,"canonical bootstrap has unexpected parent")
                else:
                    require(p is not None and not p.startswith(branch+":"),"fork origin unresolved")
        # Validate lineage closure and cycles across all branches.
        for ref in generations:
            seen=set(); cursor=ref
            while cursor is not None:
                require(cursor in generations and cursor not in seen,"missing or cyclic parent: "+str(cursor))
                seen.add(cursor); cursor=generations[cursor]["parent"]
        if "exports" in top:
            for name in sorted(children(root/"exports")):
                require(name.startswith("backup-") and is_uuid(name[7:]),"unresolved backup stage")
                directory=root/"exports"/name
                exact(directory,{"backup.vsdb","melonDS DS"})
                raw,b=record(directory/"backup.vsdb",BACKUP,"record_sha256",4096)
                identity(b, expected_identity); pos(b["created_ms"]); seq=pos(b["source_sequence"])
                require(b["format"]=="PLUMP_DS_VIRTUAL_SD_BACKUP" and b["version"]=="1" and
                        b["status"]=="complete" and b["backup_id"]==name[7:],"bad backup identity")
                source=key(b["source_branch_id"],b["source_generation_id"])
                require(source in generations,"foreign/missing backup source lineage")
                src=generations[source]; m=src["fields"]
                require(seq==src["sequence"] and b["source_manifest_sha256"]==src["manifest_sha256"] and
                        b["source_head_sha256"]==expected_head(m,src["manifest_sha256"]) and
                        b["image_sha256"]==m["image_sha256"] and parent(b)==src["parent"],
                        "backup source dependency conflict")
                backups.append({"id":b["backup_id"],"source":source,"path":str(directory.relative_to(root)),
                                "manifest_sha256":sha(raw),"image_sha256":b["image_sha256"],
                                "allocated_bytes":verified_image(directory,b)})
        require(set(pins)<=set(generations),"unknown explicit pin")
        require(snapshot(root)==before,"inventory changed during verification")
        for ref,g in generations.items():
            g["representation"]="raw-required" if ref in heads or ref in pins else "cold-copy-candidate"
            g["reasons"]=(["HEAD-slot"] if ref in heads else [])+(["explicit-pin"] if ref in pins else [])
            # Cold candidates retain all metadata AND reconstructible image bytes.
        plan={"version":1,"scope":"owned-host-game-only","deletion_allowed":False,
              "migration_allowed":False,"global_namespace_lock_proven":False,
              "identity":expected_identity,"generations":generations,"heads":heads,"backups":backups,
              "pins":sorted(set(pins)),"inventory_sha256":sha(json.dumps(before,sort_keys=True).encode()),
              "caveat":"No app-wide lock for branch/export creation, checkpoints or detached stages. Not a production plan."}
        plan["plan_sha256"]=sha(json.dumps(plan,sort_keys=True,separators=(",",":")).encode())
        return plan


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root",type=Path)
    parser.add_argument("--pin",action="append",default=[])
    args=parser.parse_args()
    try:
        print(json.dumps(inspect(args.root,args.pin),sort_keys=True,indent=2))
    except (Rejected,OSError,ValueError,subprocess.SubprocessError) as error:
        print("RETENTION_REJECTED: "+str(error),file=sys.stderr)
        return 1
    return 0


if __name__=="__main__":
    raise SystemExit(main())
