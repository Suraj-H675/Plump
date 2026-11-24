#!/usr/bin/env python3
"""Reuse real E4L core harness; only generated or pinned local licensed inputs."""
from pathlib import Path
import hashlib,runpy,sys
ROOT=Path(__file__).resolve().parents[2]
BUILD=ROOT/"app/build/p4-e4n"
FILES={"directory":"directory.nds","nested":"nested-64m.nds","input-8m":"input-8m.nds","input-32m":"input-32m.nds","input-64m":"input-64m.nds"}
def schedule(fixture,frame,action,port,device,index,key):
    return int(not port and device==1 and not index and key==8 and action!="none" and 115<=frame<128)
if __name__=="__main__":
    if len(sys.argv)!=8 or sys.argv[1] not in FILES:raise ValueError("Unknown test fixture")
    fixture=sys.argv[1];rom=BUILD/"roms"/FILES[fixture]
    if rom.resolve()!=rom or not rom.is_file():raise ValueError("Missing scoped input")
    spec={fixture:(str(rom.relative_to(ROOT)),hashlib.sha256(rom.read_bytes()).hexdigest())}
    harness=runpy.run_path(str(ROOT/"tests/roms/verify-p4-e4l-native.py"))
    harness["main"](sys.argv,build=BUILD,fixtures=spec,schedule=schedule)
