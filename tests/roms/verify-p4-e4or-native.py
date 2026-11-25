#!/usr/bin/env python3
"""Corrected pinned experimental core; reuse the E4L real-core driver."""
from pathlib import Path
import hashlib,runpy,sys,ctypes as ct,os
ROOT=Path(__file__).resolve().parents[2]
B=ROOT/"app/build/p4-e4or"
CORE=B/"core/host-build-isolated/src/libretro/melondsds_libretro.so"
SHA="80bd1ae5891c39915bfc79b5fea23ff8ff737215819e6a8e82745a47ffa1512c"
ROM=B/"roms/nested-64m.nds"
RAW="a151f34acd7895e834bdf34e1664ab4c547b0f45116d8d6fcc6168546221e4b5"
def schedule(fixture,frame,action,port,device,index,key):
    return int(not port and device==1 and not index and key==8 and action!="none" and 115<=frame<128)
if __name__=="__main__":
    if len(sys.argv)!=8 or sys.argv[1]!="nested" or ROM.resolve()!=ROM:raise ValueError("Outside E4O scope")
    main=runpy.run_path(str(ROOT/"tests/roms/verify-p4-e4l-native.py"))["main"]
    main.__globals__.update(CORE=CORE,CORE_SHA=SHA)
    class Rejected(Exception):pass
    fault=sys.argv[5]=="fault-provision" or sys.argv[5]=="fault-session"
    kw={}
    if fault:
        sys.argv[5]="provision" if sys.argv[5]=="fault-provision" else "sd"
        image=Path(sys.argv[2])/"melonDS DS/dldi_sd_card.bin"
        def digest(p):
            with p.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()
        before=digest(image)
        baseline=(len(os.listdir("/proc/self/fd")),len(os.listdir("/proc/self/task")))
        lib=ct.CDLL(None)
        lib.plump_fault_arm_site.argtypes=[ct.c_char_p,ct.c_uint,ct.c_int,ct.c_int]
        def fail(core,info):
            lib.plump_fault_arm_site(b"FATStorage10InjectFile",1,0,0)
            loaded=bool(core.retro_load_game(ct.byref(info)))
            assert lib.plump_fault_disarm_site()==1 and not loaded
            assert digest(image)==before
        def retired(core):
            assert lib.plump_fault_live()==0
            assert (len(os.listdir("/proc/self/fd")),len(os.listdir("/proc/self/task")))==baseline
            assert digest(image)==before
            assert not (Path(sys.argv[4])/"receipt.txt").exists()
            print("CONTROLLED_TRANSACTION_ALLOCATION_REJECTION",flush=True)
            raise Rejected()
        kw=dict(failure_probe=fail,retired_probe=retired)
    try:
        main(sys.argv,build=B,fixtures={"nested":(str(ROM.relative_to(ROOT)),RAW)},schedule=schedule,**kw)
    except Rejected:sys.exit(42)
