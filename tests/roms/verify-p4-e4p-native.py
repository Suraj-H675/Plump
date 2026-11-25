#!/usr/bin/env python3
"""Actual frozen melonDS, licensed EEPROM fixture, isolated synchronous test worker.

The Java owner drives every run/capture/restore boundary. This process has no
authority to publish a PLSV, checkpoint or timeline; it only writes evidence
into its fresh result directory. No owner ROMs or arbitrary state import.
"""
import ctypes as ct
import hashlib
from pathlib import Path
import runpy
import struct
import sys
import time

ROOT=Path(__file__).resolve().parents[2]
BUILD=ROOT/"app/build/p4-e4p"
CORE=ROOT/"app/build/p4-e4or/core/host-build-isolated/src/libretro/melondsds_libretro.so"
CORE_SHA="80bd1ae5891c39915bfc79b5fea23ff8ff737215819e6a8e82745a47ffa1512c"
ROM="app/build/p4-e4m/roms/cartridge/plump_e4m_cartridge.nds"
ROM_SHA="fb4a27fc4f26179ae6e6dcef28d028798f66c8d46ea6fe7684aca7e0759449f6"

def sha(b):return hashlib.sha256(b).hexdigest()
def snapshot(core,region):
    n=core.retro_get_memory_size(region);p=core.retro_get_memory_data(region)
    assert p and n==(8192 if region==0 else 4194304)
    return ct.string_at(p,n)
def put(core,data):
    assert len(data)==8192
    p=core.retro_get_memory_data(0);assert p
    ct.memmove(p,data,len(data))
    assert snapshot(core,0)==data
def split_state(state,native):
    assert len(state)>=16 and state[:8]==b"MELN\x0e\x00\x00\x00"
    assert struct.unpack_from("<I",state,8)[0]==len(state)
    tags={};p=16
    while p<len(state):
        tag,n=struct.unpack_from("<4sI",state,p)
        assert n>=16 and p+n<=len(state) and tag not in tags
        tags[tag]=(p,n);p+=n
    assert p==len(state)
    p,n=tags[b"NDCS"]
    assert n==61+len(native) and struct.unpack_from("<I",state,p+39)[0]==len(native)
    assert state[p+43:p+43+len(native)]==native
    p,n=tags[b"NDSG"]
    assert n>=20+4194304
    return state[p+20:p+20+4194304]
def owned(raw):
    p=Path(raw).absolute()
    if not p.is_relative_to(BUILD) or p.resolve()!=p or p==BUILD:
        raise ValueError("Outside owned E4P test root")
    return p
def write_fresh(path,data):
    with path.open("xb") as f:f.write(data)
def response(value):
    print("E4P_RESPONSE "+value,flush=True)
def main():
    global BUILD,ROM,ROM_SHA
    if len(sys.argv) not in (4,5):raise ValueError("SAVE SYSTEM RESULT [alpha|beta]")
    if len(sys.argv)==5:
        variant=sys.argv[4]
        phase="p4-e4q"
        if variant.startswith("e4r-"):
            phase="p4-e4r";variant=variant[4:]
        elif variant.startswith("e4s-"):
            phase="p4-e4s";variant=variant[4:]
        BUILD=ROOT/"app/build"/phase
        assert variant in ("alpha","beta","audio") and (variant!="audio" or phase in ("p4-e4r","p4-e4s"))
        ROM="app/build/"+phase+"/roms/"+variant+".nds"
        ROM_SHA={"alpha":ROM_SHA,"beta":"208b0e263da0c6820175b871c39bdcb2e331390cf5725a821218b8f0d03d1a02",
                 "audio":"e20554ef3117ea774d0f572148837637716d1c4af49b0f4b3c8ca17007c20a67"}[variant]
    save,system,result=(owned(p) for p in sys.argv[1:4])
    def session(core,run):
        response("READY")
        for line in sys.stdin:
            fields=line.strip().split(" ");op=fields[0]
            try:
                if op=="RUN":
                    count=int(fields[1]);kind=fields[2]
                    assert kind in ("none","write")
                    start=time.monotonic_ns()
                    n,p,a,crc=run(count,kind)
                    response(f"OK RUN frames={n} polls={p} audio={a} crc={crc} ms={(time.monotonic_ns()-start)//1000000}")
                elif op=="SNAPSHOT":
                    data=snapshot(core,0);write_fresh(owned(fields[1]),data)
                    response("OK SNAPSHOT "+sha(data))
                elif op=="CAPTURE":
                    before=snapshot(core,0)
                    start=time.monotonic_ns();n=core.retro_serialize_size()
                    sized=time.monotonic_ns()
                    assert 0<n<=64*1024*1024
                    buf=ct.create_string_buffer(n);allocated=time.monotonic_ns()
                    assert core.retro_serialize(buf,n)
                    serialized=time.monotonic_ns()
                    state=buf.raw
                    elapsed=(time.monotonic_ns()-start)//1000000
                    assert snapshot(core,0)==before
                    ram=split_state(state,before)
                    assert ram==snapshot(core,2)
                    write_fresh(owned(fields[1]),state);write_fresh(owned(fields[2]),before)
                    response(f"OK CAPTURE state={sha(state)} native={sha(before)} ram={sha(ram)} bytes={n} ms={elapsed} sizeUs={(sized-start)//1000} allocUs={(allocated-sized)//1000} serializeUs={(serialized-allocated)//1000}")
                elif op=="NATIVE":
                    data=owned(fields[1]).read_bytes();put(core,data)
                    response("OK NATIVE "+sha(data))
                elif op=="PAIR":
                    state=owned(fields[1]).read_bytes();native=owned(fields[2]).read_bytes()
                    expected_ram=split_state(state,native)
                    before=snapshot(core,2)
                    n=core.retro_serialize_size();assert len(state)==n
                    buf=ct.create_string_buffer(state)
                    start=time.monotonic_ns()
                    if not core.retro_unserialize(buf,n):
                        response("FAIL ACTUAL_UNSERIALIZE_FALSE");continue
                    assert snapshot(core,0)==native, "Actual restored SRAM mismatch (no overlay)"
                    after=snapshot(core,2)
                    assert after==expected_ram and before!=after, "Actual machine RAM restore not demonstrated"
                    response(f"OK PAIR state={sha(state)} native={sha(native)} ram={sha(after)} previousRam={sha(before)} ms={(time.monotonic_ns()-start)//1000000}")
                elif op=="QUIT":
                    response("OK QUIT");return
                else:raise ValueError("Unsupported test command")
            except (AssertionError,ValueError,OSError,RuntimeError) as e:
                response("FAIL "+str(e))
        raise RuntimeError("Unexpected command channel termination")
    def schedule(fixture,frame,action,port,device,index,key):
        return int(action=="write" and not port and device==1 and not index and key==8 and 115<=frame<128)
    harness=runpy.run_path(str(ROOT/"tests/roms/verify-p4-e4l-native.py"))["main"]
    harness.__globals__.update(CORE=CORE,CORE_SHA=CORE_SHA)
    harness(["","cartridge",str(save),str(system),str(result),"plain","180","none"],
        build=BUILD,fixtures={"cartridge":(ROM,ROM_SHA)},schedule=schedule,session_probe=session)
if __name__=="__main__":main()
