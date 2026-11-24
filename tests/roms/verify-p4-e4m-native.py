#!/usr/bin/env python3
"""Host evidence only: reuse E4L real-core harness on local licensed builds.
The app does not consume this fixture map or any of these identities.
"""
import hashlib
import pathlib
import re
import runpy
import subprocess
import sys

ROOT=pathlib.Path(__file__).resolve().parents[2]
BUILD=ROOT/"app/build/p4-e4m"
SOURCES={
    "paint":"paint/plump_e4m_paint.nds",
    "cartridge":"cartridge/plump_e4m_cartridge.nds",
    "input":"key_input/input_keys.nds",
    "nitro":"nitrofs_posix/fs_nitrofs_posix.nds",
    "directory":"directory/fs_directory.nds",
}
def schedule(fixture,frame,action,port,device,index,key):
    if port or device!=1 or index or action=="none":return 0
    return int(115<=frame<128 and key==(0 if action=="rewrite" else 8))

if __name__=="__main__":
    if len(sys.argv) not in (8,9) or sys.argv[1] not in SOURCES:raise SystemExit("Unknown scoped workload")
    fixture=sys.argv[1]
    rom=BUILD/"roms"/SOURCES[fixture]
    if rom.resolve()!=rom or not rom.is_file():raise ValueError("Untrusted input")
    check=subprocess.check_output([str(BUILD/"runtime-probe"),str(rom)],text=True,stderr=subprocess.STDOUT)
    expected_mode={"paint":3,"directory":3,"input":2,"nitro":3,"cartridge":1}[fixture]
    if not re.search(rf"ADMITTED mode={expected_mode} sram=",check):raise ValueError(check)
    if sys.argv[5]!="plain" and fixture not in ("paint","directory"):raise ValueError("Unapproved host SD route")
    specs={fixture:(str(rom.relative_to(ROOT)),hashlib.sha256(rom.read_bytes()).hexdigest())}
    harness=runpy.run_path(str(ROOT/"tests/roms/verify-p4-e4l-native.py"))
    harness["main"](sys.argv[:8],build=BUILD,fixtures=specs,schedule=schedule,
                    sram_in=sys.argv[8] if len(sys.argv)==9 and sys.argv[8]!="--rewind" else None,
                    sram_out=fixture=="cartridge",rewind=len(sys.argv)==9 and sys.argv[8]=="--rewind")
