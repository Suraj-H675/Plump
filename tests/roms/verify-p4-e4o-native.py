#!/usr/bin/env python3
"""Corrected pinned experimental core; reuse the E4L real-core driver."""
from pathlib import Path
import hashlib,runpy,sys
ROOT=Path(__file__).resolve().parents[2]
B=ROOT/"app/build/p4-e4o"
CORE=B/"core/host-build-isolated/src/libretro/melondsds_libretro.so"
SHA="497e0a0f898f96b6458699c20f4f77eda9a42235e6e450a6fef037f59997ee40"
ROM=B/"roms/nested-64m.nds"
RAW="a151f34acd7895e834bdf34e1664ab4c547b0f45116d8d6fcc6168546221e4b5"
def schedule(fixture,frame,action,port,device,index,key):
    return int(not port and device==1 and not index and key==8 and action!="none" and 115<=frame<128)
if __name__=="__main__":
    if len(sys.argv)!=8 or sys.argv[1]!="nested" or ROM.resolve()!=ROM:raise ValueError("Outside E4O scope")
    main=runpy.run_path(str(ROOT/"tests/roms/verify-p4-e4l-native.py"))["main"]
    main.__globals__.update(CORE=CORE,CORE_SHA=SHA)
    main(sys.argv,build=B,fixtures={"nested":(str(ROM.relative_to(ROOT)),RAW)},schedule=schedule)
