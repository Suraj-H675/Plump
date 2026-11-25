#!/usr/bin/env python3
"""Controller for one explicitly selected E4S disposable test installation.

Approves no retirement without an independently verified archive of every
prior history object and a closed dependency plan. No device shell deletion
is performed here. The app rechecks its entire live inventory under its lease.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import tarfile
import time
import urllib.parse
import xml.etree.ElementTree as ET
import gzip
import shutil
import shlex
import tempfile
from typing import NamedTuple

S=runpy.run_path(str(Path(__file__).with_name("p4-e4s-retention.py")))
PKG="dev.plump.emulator.e4retention"
EXCHANGE="cache/e4s-exchange"
LOG="files/e4m-runtime-evidence.log"
ROM_FILES={"alpha.nds":"fb4a27fc4f26179ae6e6dcef28d028798f66c8d46ea6fe7684aca7e0759449f6",
           "beta.nds":"208b0e263da0c6820175b871c39bdcb2e331390cf5725a821218b8f0d03d1a02",
           "audio.nds":"e20554ef3117ea774d0f572148837637716d1c4af49b0f4b3c8ca17007c20a67"}
need=S["need"];uid=S["uid"];digest=S["digest"];sync=S["sync"];publish=S["publish"]

class TargetLost(RuntimeError):
    """The selected transport/run can no longer be verified. Never acknowledge."""


class Target(NamedTuple):
    device: str
    owner: str
    exchange: str   # device:inode of the original disposable exchange directory


def adb(device, *args, timeout=20, data=None):
    try:
        proc = subprocess.run(["adb", "-s", device, *args], input=data, capture_output=True,
                              timeout=timeout, check=True)
    except (OSError, subprocess.SubprocessError) as exc:
        raise TargetLost("Lost the selected test device or its disposable run") from exc
    return proc.stdout


def package_shell(script):
    # One quoted remote command; shell -T uses raw streams without a terminal.
    return shlex.join(["run-as", PKG, "sh", "-c", script])


def verify_target(device, expected_owner):
    need(isinstance(device, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,254}", device),
         "an explicit test-device serial is required")
    need(uid(expected_owner), "a canonical disposable run UUID is required")
    need(adb(device, "get-state").strip() == b"device", "test device is not ready")
    need(adb(device, "get-serialno").strip() == device.encode("ascii"),
         "ADB did not resolve the selected serial exactly")
    need(adb(device, "shell", "getprop", "ro.product.model").strip() == b"I2202",
         "selected device is not the I2202 target qualified for this test")
    # cd pins the package's actual exchange for the lifetime of this shell.
    body = (f"test ! -L {EXCHANGE} && cd {EXCHANGE} && test -f owned && test ! -L owned && "
            f'test "$(cat owned)" = {expected_owner} && stat -c %d:%i .')
    stamp = adb(device, "shell", "-T", package_shell(body)).strip()
    if not re.fullmatch(rb"[0-9]{1,20}:[0-9]{1,20}", stamp):
        raise TargetLost("Cannot identify the original disposable exchange")
    return Target(device, expected_owner, stamp.decode("ascii"))


def bound_command(target, body, *, archive_root=False):
    # Every data-bearing call checks the original UUID and directory identity
    # *inside the same remote shell* before and after work. Never resolve a
    # later ack destination from an absolute pathname after this cd.
    where = EXCHANGE if archive_root else "."
    marker = f"{where}/owned"
    enter = "" if archive_root else f"test ! -L {EXCHANGE} && cd {EXCHANGE} || exit 71; "
    # If the exchange was renamed/replaced while this command is running,
    # the pinned cwd is still the old one. Also require its live parent entry.
    mapped = "" if archive_root else f'test "$(stat -c %d:%i ../e4s-exchange)" = {target.exchange} && '
    check = (f"valid() {{ test ! -L {where} && test -f {marker} && test ! -L {marker} && "
             f'test "$(stat -c %d:%i {where})" = {target.exchange} && '
             f'{mapped}test "$(cat {marker})" = {target.owner}; }}; ')
    return package_shell(enter + check + "valid || exit 71; " + body + " || exit 72; valid || exit 71")


def checked(target, body, *, data=None):
    return adb(target.device, "shell", "-T", bound_command(target, body), data=data)


def archive(target, path):
    # Stage only an owner-private temporary stream. Never retain a successful
    # archive unless its single owner marker and the live endpoint still agree.
    checked(target, ":")
    with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".capture-") as raw:
        command = bound_command(target, "tar -cf - .", archive_root=True)
        try:
            proc = subprocess.Popen(["adb", "-s", target.device, "shell", "-T", command],
                                    stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            with proc:
                try:
                    with gzip.GzipFile(fileobj=raw, mode="wb", compresslevel=1) as zipped:
                        shutil.copyfileobj(proc.stdout, zipped, 1024 * 1024)
                    if proc.wait(timeout=15) != 0:
                        raise TargetLost("Disposable capture no longer verified")
                finally:
                    if proc.poll() is None:
                        proc.kill()
        except (OSError, subprocess.SubprocessError) as exc:
            raise TargetLost("Disposable capture transport unavailable") from exc
        raw.flush()
        os.fsync(raw.fileno())
        raw.seek(0)
        matches = 0
        try:
            with tarfile.open(fileobj=raw, mode="r:gz") as tar:
                for member in tar:
                    if str(Path(member.name)) == f"{EXCHANGE}/owned":
                        if not member.isreg() or member.size > 64:
                            raise TargetLost("Invalid archived owner marker")
                        with tar.extractfile(member) as record:
                            if record.read().strip() != target.owner.encode("ascii"):
                                raise TargetLost("Archive belongs to a different disposable run")
                        matches += 1
        except (tarfile.TarError, EOFError) as exc:
            raise TargetLost("Incomplete disposable capture") from exc
        if matches != 1:
            raise TargetLost("Missing or ambiguous archived owner marker")
        checked(target, ":")
        os.link(raw.name, path)  # Atomic, no replacement; temp removed on every return.
        sync(path.parent)

def extract(arc,dest):
    dest.mkdir();seen={}
    with tarfile.open(arc,"r:gz") as tar:
        for m in tar:
            p=Path(m.name)
            need(not p.is_absolute() and ".." not in p.parts and len(p.parts)<=32,"unsafe archive member")
            name=str(p)
            need(name not in seen and len(seen)<50000 and (m.isdir() or m.isreg()),"linked/unexpected archive member")
            target=dest/p
            if m.isdir():target.mkdir(parents=True,exist_ok=True);seen[name]=("dir",None,None)
            else:
                need(m.size<=64*1024*1024+4096,"oversized archive object")
                target.parent.mkdir(parents=True,exist_ok=True)
                with target.open("xb") as f:
                    shutil.copyfileobj(tar.extractfile(m),f,1024*1024)
                need(target.stat().st_size==m.size,"archive length")
                seen[name]=("file",m.size,digest(target))
    # No omitted directory entries, no aliases.
    actual=S["content"](S["tree"](dest))
    need(seen==actual,"archive extraction inventory mismatch")
    return seen

def stable(path):
    return path!=LOG and path!=EXCHANGE and not path.startswith(EXCHANGE+"/")

def compare(req, extracted):
    expected={k:(v["type"],v["size"] if v["type"]=="file" else None,v["sha"]) for k,v in req["inventory"].items()}
    need(expected=={k:v for k,v in extracted.items() if stable(k)},"live/archived authority inventory mismatch")

def preferences(private):
    p=private/"shared_prefs"
    if not p.exists():return
    need({f.name for f in p.iterdir()}=={"e4q-resume-reference.xml"},"unknown preference namespace")
    doc=ET.parse(p/"e4q-resume-reference.xml").getroot()
    need(doc.tag=="map" and len(doc)==2 and all(x.tag=="string" for x in doc),"unknown preference fields")
    values={x.attrib["name"]:x.text for x in doc}
    need(set(values)=={"uri","sha"},"unexpected resume fields")
    uri=urllib.parse.urlparse(values["uri"])
    docid=urllib.parse.unquote(uri.path)
    prefix="/document/primary:Download/Plump-E4S-20261125/"
    need(uri.scheme=="content" and uri.netloc=="com.android.externalstorage.documents" and docid.startswith(prefix) and
         ROM_FILES.get(docid[len(prefix):])==values["sha"],"unknown external SAF reference")

def respond(target, nonce, ack):
    need(uid(nonce), "invalid request ID")
    request_sha = ack["request_sha256"]
    need(re.fullmatch(r"[0-9a-f]{64}", request_sha), "invalid request digest")
    request = f"req-{nonce}.json"
    tmp = f".ack-{nonce}.tmp"
    final = f"ack-{nonce}.json"
    # Check inside the pinned exchange before accepting bytes and immediately
    # before publishing. A different run must not receive even a refusal.
    same_request = (f"test -f {request} && test ! -L {request} && "
                    f'test "$(sha256sum {request})" = "{request_sha}  {request}"')
    body = (f"umask 077; set -C; {same_request} && test ! -e {final} && "
            f"cat > {tmp} && valid && {same_request} && test ! -e {final} && mv {tmp} {final}")
    raw = (json.dumps(ack, sort_keys=True) + "\n").encode()
    checked(target, body, data=raw)
    # A lost return or reinstall must not become a local success or trigger retry.
    checked(target, ":")

def handle(target, base, nonce):
    need(uid(nonce), "invalid request ID")
    raw=checked(target, f"cat req-{nonce}.json")
    req=json.loads(raw);need(req["nonce"]==nonce and req["rom"] in ROM_FILES.values() and 3<=req["cap"]<=16,"invalid request scope")
    tx=base/nonce;tx.mkdir()
    (tx/"request.json").write_bytes(raw)
    ack={"nonce":nonce,"request_sha256":hashlib.sha256(raw).hexdigest(),"approved":False}
    start=time.monotonic()
    try:
        arc=tx/"before.tar.gz"
        archive(target, arc);archive_sha=digest(arc)
        private=tx/"private";actual=extract(arc,private)
        compare(req,actual)
        need(digest(private/EXCHANGE/f"req-{nonce}.json")==ack["request_sha256"],"request not archived")
        preferences(private)
        allocation={("." if k=="files" else k[6:]):v["blocks"] for k,v in req["inventory"].items()
                    if k=="files" or k.startswith("files/")}
        cap=req["cap"];pins=[req["pin"]] if req["pin"] else []
        need(all(uid(x) for x in pins),"bad live pin")
        plan=S["inspect"](private/"files",cap,cap*20*S["MIB"],2*cap*20*S["MIB"],pins,req["replacement"],
                          device=True,allocation=allocation)
        # A replacement must be independently verified against the archive,
        # and earlier exact recovery must already have been replayed.
        rs=[r for r in plan["slots"].values() if r["rom_sha256"]==req["rom"] and r["kind"]=="auto"]
        current=plan["native"][req["rom"]]
        gen=max(map(int,current));native=current[str(gen)]
        earlier=[r for r in plan["slots"].values() if r["rom_sha256"]==req["rom"] and
                 int(r["native_generation"])==gen and r["native_sha256"]==native and "replay receipt" in r["protection"] and r["id"]!=req["replacement"]]
        need(earlier,"no prior independently replayed exact recovery")
        if req["replacement"] is None:
            need(len(rs)==cap and plan["budget_satisfied"] and any(r["eligible"] for r in rs),"no eligible successor headroom")
        else:
            need(len(rs)==cap+1 and plan["budget_satisfied"] and len(plan["selected"])==1,"no single dependency-closed retirement")
            old=plan["slots"][plan["selected"][0]]
            need(old["rom_sha256"]==req["rom"] and old["eligible"],"wrong candidate")
            replacement=plan["slots"][req["replacement"]]
            earlier=[r for r in earlier if int(r["generation"])<int(replacement["generation"])]
            need(earlier,"no earlier replayed exact recovery")
            ack.update(candidate=old["id"],earlier=max(earlier,key=lambda r:int(r["generation"]))["id"])
        publish(tx/"plan.json",plan)
        publish(tx/"verified-inventory.json",{k:list(v) for k,v in actual.items()})
        ack.update(approved=True,archive_sha256=archive_sha,plan_sha256=digest(tx/"plan.json"))
    except TargetLost:
        raise
    except Exception as e:
        ack["reason"]=str(e)
        print("REFUSED",nonce,repr(e),flush=True)
    respond(target, nonce, ack)
    publish(tx/"approval.json",ack)
    if ack["approved"]:
        print("VERIFIED", nonce, "ms", int((time.monotonic()-start)*1000), flush=True)

def main():
    a=argparse.ArgumentParser();a.add_argument("base",type=Path);a.add_argument("--seconds",type=int,default=1200)
    a.add_argument("--device", required=True, metavar="SERIAL", help="exact serial of the intended test device")
    a.add_argument("--run-id", required=True, metavar="UUID", help="owner marker of the fresh disposable test installation")
    args=a.parse_args();base=args.base.resolve()
    need(base.is_relative_to(S["OWNED"]) and base.name=="requests" and not base.exists(),"fresh owned controller output")
    target=verify_target(args.device, args.run_id)
    base.mkdir(parents=True)
    end=time.monotonic()+args.seconds
    while time.monotonic()<end:
        # An ambiguous poll is terminal: do not auto-rebind after a disconnect.
        entries=checked(target,"ls").decode().split()
        for n in entries:
            m=re.fullmatch(r"req-([0-9a-f-]{36})[.]json",n)
            if m and uid(m[1]) and not (base/m[1]).exists():
                try:handle(target, base, m[1])
                except TargetLost:raise
                except Exception as e:print("CONTROLLER_ERROR",m[1],repr(e),flush=True)
        time.sleep(.3)

if __name__=="__main__":main()
