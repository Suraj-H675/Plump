#!/usr/bin/env python3
"""Stack-selected C++ allocation fault during init/load; real same-process retry.
All image paths are owned copies, never an authoritative image. Trace mode is
development-only and does not count as fault verification.
"""
import ctypes as ct
import hashlib, os, pathlib, runpy, shutil, sys
ROOT=pathlib.Path(__file__).resolve().parents[2]
B=ROOT/"app/build/p4-e4or"
CORE=B/"core/host-build-isolated/src/libretro/melondsds_libretro.so"
SHA="80bd1ae5891c39915bfc79b5fea23ff8ff737215819e6a8e82745a47ffa1512c"
CART=ROOT/"app/build/p4-e4m/roms/cartridge/plump_e4m_cartridge.nds"
SD=B/"roms/nested-64m.nds"
CART_SHA="fb4a27fc4f26179ae6e6dcef28d028798f66c8d46ea6fe7684aca7e0759449f6"
SD_SHA="a151f34acd7895e834bdf34e1664ab4c547b0f45116d8d6fcc6168546221e4b5"
SEED=ROOT/"app/build/p4-e3a/baseline/dldi_sd_card.bin"
SEED_SHA="14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e"
SRAM=ROOT/"app/build/p4-e4o/fault-sram/verified-native.bin"
SRAM_SHA="b4d4674129a630ac45507b62713dfdcbe70e70d42de945e32e18dfecb1f127bf"
AFTER_SHA="6fd2bc968e9507b0d854ca0980f83c9b603a6a1455d69607ad9e289ee645e07b"
def digest(p):
    with p.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()
def resources():
    # os.listdir includes its own temporary fd in both snapshots.
    return (len(os.listdir("/proc/self/fd")),len(os.listdir("/proc/self/task")))
def main():
    if len(sys.argv)!=8:raise ValueError("label cart|sd init|load symbol nth once|persistent|trace fresh|existing")
    label,mode,phase,symbol,nth,policy,route=sys.argv[1:]
    if not label.replace("-","").isalnum() or mode not in ("cart","sd") or phase not in ("init","load") or policy not in ("once","persistent","trace") or route not in ("fresh","existing"):raise ValueError("bad fault plan")
    if not SHA or digest(CORE)!=SHA:raise ValueError("corrected core identity mismatch")
    base=B/("fault-"+label);base.mkdir()
    save=base/"save";system=base/"system";result=base/"result"
    for d in (save,system,result):d.mkdir()
    prior=None
    if mode=="sd":
        if route=="fresh":prior=SEED;expected=SEED_SHA
        else:
            # Frozen corrected-candidate history, independently verified first.
            candidates=list((B/"nested-history/files").rglob("dldi_sd_card.bin"))
            prior=next(p for p in candidates if p.parent.parent.parent.name=="generations" and digest(p)==(B/"host-generation4.sha256").read_text().strip())
            expected=digest(prior)
        assert digest(prior)==expected and prior.resolve()==prior
        authoritative=base/"verified-image.bin"
        shutil.copyfile(prior,authoritative)
        image=save/"melonDS DS/dldi_sd_card.bin";image.parent.mkdir();shutil.copyfile(authoritative,image)
    else:
        expected=SRAM_SHA;prior=SRAM;authoritative=base/"verified-native.bin";shutil.copyfile(prior,authoritative)
        assert digest(authoritative)==expected
        image=None
    head=tuple((p,digest(p)) for p in (B/"nested-history/files").rglob("HEAD.*")) if route=="existing" else ()
    lib=ct.CDLL(None)
    lib.plump_fault_arm_site.argtypes=[ct.c_char_p,ct.c_uint,ct.c_int,ct.c_int]
    for n in ("disarm_site","matches","live","hits"):getattr(lib,"plump_fault_"+n).restype=ct.c_uint
    symbol_bytes=symbol.encode()
    trace=policy=="trace"
    resource_baseline=[]
    def fail(core,info):
        # Retire initial baseline to establish a no-core resource inventory.
        # For load faults, re-register is not necessary when only taking the
        # baseline before retro_init: use the harness's before_init callback.
        if phase=="init":
            raise AssertionError("init injection must use before_init")
        initial=resources()
        lib.plump_fault_arm_site(symbol_bytes,int(nth),policy=="persistent",trace)
        loaded=bool(core.retro_load_game(ct.byref(info)))
        hits=(lib.plump_fault_hits() if policy=="persistent" else lib.plump_fault_disarm_site());matches=lib.plump_fault_matches()
        if trace:
            assert loaded and hits==0
        else:
            assert hits>=1 and not loaded,(label,hits,matches,loaded)
            assert policy=="persistent" or hits==1
            assert digest(prior)==digest(authoritative)==expected
            if image is not None: assert digest(image)==expected,(label,"working image changed on load failure")
            else: assert not any(p.is_file() for p in save.rglob("*"))
            print("CONTROLLED_LOAD_FALSE",label,"hits",hits,"matches",matches,"resources",initial,flush=True)
        # Harness executes real unload/deinit and rebind, then valid load.
    def init_fault(core,info):
        initial=resources();resource_baseline.append(initial)
        if phase=="init":
            lib.plump_fault_arm_site(symbol_bytes,int(nth),policy=="persistent",trace)
        core.retro_init()
        if phase=="init":
            # A failed void init must be reported as false by the next C ABI call.
            loaded=bool(core.retro_load_game(ct.byref(info)))
            hits=(lib.plump_fault_hits() if policy=="persistent" else lib.plump_fault_disarm_site());matches=lib.plump_fault_matches()
            if trace:assert loaded and hits==0
            else:
                assert hits>=1 and not loaded,(label,hits,matches,loaded)
                print("CONTROLLED_INIT_LOAD_FALSE",label,"hits",hits,"matches",matches,flush=True)
    def retired(core):
        final_hits=lib.plump_fault_disarm_site()
        print("FAULT_COUNT_THROUGH_RETIREMENT",final_hits,flush=True)
        actual=resources()
        live=lib.plump_fault_live()
        print("RETIRED_RESOURCES",label,"baseline",resource_baseline[0],"after",actual,"live",live,flush=True)
        assert actual==resource_baseline[0],(label,"fd/thread leak",actual,resource_baseline[0])
        # Track operator new/new[] allocations from arm to retirement.
        if not trace:assert live==0,(label,"tracked C++ allocation leak",live)
        assert digest(prior)==digest(authoritative)==expected
        assert all(digest(p)==h for p,h in head)
        if not trace:
            assert not (result/"receipt.txt").exists()
            assert not (result/"sram.bin").exists()
    harness=runpy.run_path(str(ROOT/"tests/roms/verify-p4-e4l-native.py"))["main"]
    harness.__globals__.update(CORE=CORE,CORE_SHA=SHA)
    fixture="cartridge" if mode=="cart" else "nested"
    rom,sha=(CART,CART_SHA) if mode=="cart" else (SD,SD_SHA)
    def schedule(f,frame,action,port,device,index,key):
        return int(not port and device==1 and not index and key==8 and 115<=frame<128)
    harness(["",fixture,str(save),str(system),str(result),"plain" if mode=="cart" else "sd","240","write"],
        build=B,fixtures={fixture:(str(rom.relative_to(ROOT)),sha)},schedule=schedule,
        sram_in=str(authoritative) if mode=="cart" else None,sram_out=mode=="cart",
        failure_probe=(fail if phase=="load" else lambda core,info:None),
        init_probe=init_fault,retired_probe=retired)
    assert digest(prior)==digest(authoritative)==expected
    assert all(digest(p)==h for p,h in head)
    if mode=="cart":assert digest(result/"sram.bin")==AFTER_SHA
    else:assert (result/"receipt.txt").read_text().strip().split(",")[-1]=="1"
    print("PASS_ALLOCATION_RECOVERY",label,flush=True)
if __name__=="__main__":main()
