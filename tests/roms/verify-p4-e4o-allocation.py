#!/usr/bin/env python3
"""Actual Libretro load failure/retry in one owned host process.
Requires the one-shot host-only operator new[] interposer.
"""
import ctypes as ct
import hashlib, pathlib, runpy, sys
ROOT=pathlib.Path(__file__).resolve().parents[2]
B=ROOT/"app/build/p4-e4o"
CORE=B/"core/host-build-isolated/src/libretro/melondsds_libretro.so"
SHA="497e0a0f898f96b6458699c20f4f77eda9a42235e6e450a6fef037f59997ee40"
ROM=ROOT/"app/build/p4-e4m/roms/cartridge/plump_e4m_cartridge.nds"
RAW="fb4a27fc4f26179ae6e6dcef28d028798f66c8d46ea6fe7684aca7e0759449f6"
PAYLOAD_SHA="b4d4674129a630ac45507b62713dfdcbe70e70d42de945e32e18dfecb1f127bf"
def digest(p):return hashlib.sha256(p.read_bytes()).hexdigest()
if __name__=="__main__":
    if len(sys.argv)!=2 or sys.argv[1] not in ("gameinfo","copy","padding","sram","manager","firmware"):raise ValueError("fault site")
    site=sys.argv[1]
    base=B/("fault-"+site);base.mkdir()
    save=base/"save";system=base/"system";result=base/"result"
    for d in (save,system,result):d.mkdir()
    payload=base/"verified-native.bin"
    payload.write_bytes((ROOT/"app/build/p4-e4m/plain-cartridge/result/sram.bin").read_bytes())
    assert digest(payload)==PAYLOAD_SHA
    lib=ct.CDLL(None);lib.plump_fault_arm.argtypes=[ct.c_size_t,ct.c_uint]
    lib.plump_fault_disarm.restype=ct.c_uint
    sites={"gameinfo":(ROM.stat().st_size,1),"copy":(ROM.stat().st_size,2),"padding":(131072,3),"sram":(8192,1),"manager":(8192,2),"firmware":(131072,1)}
    size,ordinal=sites[site]
    def fail(core,info):
        lib.plump_fault_arm(size,ordinal)
        loaded=core.retro_load_game(ct.byref(info))
        hits=lib.plump_fault_disarm()
        assert hits==1 and not loaded,(site,hits,loaded)
        assert digest(payload)==PAYLOAD_SHA and not any(p.is_file() for p in save.rglob("*"))
        print("CONTROLLED_LOAD_FALSE",site,"hits",hits,flush=True)
    harness=runpy.run_path(str(ROOT/"tests/roms/verify-p4-e4l-native.py"))["main"]
    harness.__globals__.update(CORE=CORE,CORE_SHA=SHA)
    harness(["", "cartridge",str(save),str(system),str(result),"plain","180","write"],
        build=B,fixtures={"cartridge":(str(ROM.relative_to(ROOT)),RAW)},sram_in=str(payload),sram_out=True,failure_probe=fail)
    assert digest(payload)==PAYLOAD_SHA
    assert digest(result/"sram.bin")=="6fd2bc968e9507b0d854ca0980f83c9b603a6a1455d69607ad9e289ee645e07b"
    print("PASS_ALLOCATION_RECOVERY",site,flush=True)
