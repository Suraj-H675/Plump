#!/usr/bin/env python3
"""Pinned-core, legally scoped E4L host driver. No publication by this process.
Reuses the prior E2 Libretro ABI harness types; only disposable inputs/outputs.
"""
import ctypes as ct
import hashlib
import json
import os
from pathlib import Path
import resource
import runpy
import sys
import time
import zlib

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / "app/build/p4-e4l"
CORE = ROOT / "app/build/p4-e4f-candidate/host-build-isolated/src/libretro/melondsds_libretro.so"
CORE_SHA = "55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d"
# Actual built licensed fixtures only. No arbitrary paths or owner collection.
FIXTURES = {
    "input": ("app/build/p3-input-diagnostic/p3_input_diagnostic.nds", "109b7c302ade948e73b8b52081c37a380d8f1ea6a4c1be2cee062e1cd304482d"),
    "cartridge": ("app/build/p3-native-save-diagnostic/p3_save_diagnostic.nds", "6d863811a7831129b06a0aa07db5955553b69b0fc4748f1fa6e3506de45d4f70"),
    "example": ("app/build/p4-e1-b/blocksds-example-check/fs_save_data.nds", "b95e477d2d31cb0b0ec17ccc76009da82a2c7335c8728f74f6670178896ca1e4"),
    "multi": ("app/build/p4-e4l/multifile/plump_e4l_filesystem.nds", "5e14c63ddf9d7c1260105bc62f4674f0c11504de42ae795047bdb353acc0b642"),
    "nitro": ("app/build/p4-e4l/nitrofs/plump_e4l_nitrofs.nds", "1cfcedb0d3f441abaa2fd7fec1ead4c76164368ef5b1faca6817593f555a10f3"),
}
ABI = runpy.run_path(str(ROOT / "tests/roms/verify-p4-e2-real-core-session.py"))
GameInfo, Variable = ABI["GameInfo"], ABI["Variable"]
Environment, Video, Audio, AudioBatch, Poll, Input = (
    ABI[k] for k in ("Environment","Video","Audio","AudioBatch","Poll","Input"))
digest, status = ABI["sha256"], ABI["status"]
RECEIPT_KEYS = ("version","state","first_error","last_error","last_fat_result",
                "image_bytes","sectors_read","sectors_written","read_failures","write_failures",
                "dldi_read_calls","dldi_write_calls","dldi_read_failures","dldi_write_failures",
                "read_only","folder_sync","dirty","flush_attempted","flush_succeeded",
                "close_attempted","close_succeeded")

def owned(raw, build=BUILD):
    p=Path(raw).absolute()
    if not p.is_relative_to(build) or p == build or p.resolve() != p:
        raise ValueError("Only owned nonsymlink E4L build paths allowed")
    return p

def main(argv=None, *, build=BUILD, fixtures=FIXTURES, schedule=None, sram_in=None, sram_out=False, rewind=False, failure_probe=None, init_probe=None, retired_probe=None, boundary_probe=None, loaded_probe=None, session_probe=None):
    argv=sys.argv if argv is None else argv
    if len(argv)!=8: raise SystemExit("FIXTURE SAVE SYSTEM RESULT plain|sd|provision|cut-provision FRAMES none|write|rewrite")
    fixture, save, system, result, mode, frames, action=argv[1:]
    frames=int(frames)
    if fixture not in fixtures or mode not in ("plain","sd","provision","cut-provision") or action not in ("none","write","rewrite"):
        raise ValueError("Unknown licensed fixture or mode")
    if not (mode in ("provision","cut-provision") and frames==0 and action=="none") and not (mode in ("plain","sd") and 1<=frames<=360):
        raise ValueError("Unbounded or contradictory frame plan")
    save,system,result=(owned(p,build) for p in (save,system,result))
    if not save.is_dir() or not system.is_dir() or not result.is_dir():
        raise ValueError("Missing disposable directories")
    raw,expected=fixtures[fixture];rom=ROOT/raw
    if rom.is_symlink() or digest(rom)!=expected or digest(CORE)!=CORE_SHA:
        raise ValueError("Pinned licensed fixture/core mismatch")
    image=save/"melonDS DS/dldi_sd_card.bin"
    sd=mode!="plain"
    if sd:
        if image.resolve()!=image or not image.is_file() or image.stat().st_size!=134217728:
            raise ValueError("Exact owned image required before enabling SD")
        before=digest(image)
    else:
        if session_probe is None and any(save.iterdir()):raise ValueError("Fresh no-SD save directory required")
        before=None
    soft,hard=resource.getrlimit(resource.RLIMIT_FSIZE)
    resource.setrlimit(resource.RLIMIT_FSIZE,(min(soft,160*1024*1024) if soft>0 else 160*1024*1024,hard))
    options={
        b"melonds_network_mode":b"disabled",b"melonds_console_mode":b"ds",
        b"melonds_boot_mode":b"direct",b"melonds_sysfile_mode":b"builtin",
        b"melonds_render_mode":b"software",b"melonds_screen_layout1":b"top-bottom",
        b"melonds_number_of_screen_layouts":b"1",b"melonds_screen_gap":b"0",
        b"melonds_homebrew_sdcard":b"enabled" if sd else b"disabled",
        b"melonds_homebrew_readonly":b"disabled",
        b"melonds_homebrew_sync_sdcard_to_host":b"disabled",
        b"melonds_dsi_sdcard":b"disabled",b"melonds_dsi_sdcard_sync_sdcard_to_host":b"disabled",
    }
    paths={9:os.fsencode(system),30:os.fsencode(system),31:os.fsencode(save)}
    seen=set();video_count=audio_count=nonzero_samples=polls=frame=0;crc=None;center=None
    @Environment
    def environment(command,pointer):
        if not pointer:return False
        if command==3:ct.cast(pointer,ct.POINTER(ct.c_bool))[0]=False;return True
        if command in paths:ct.cast(pointer,ct.POINTER(ct.c_char_p))[0]=paths[command];return True
        if command==10:return ct.cast(pointer,ct.POINTER(ct.c_int))[0]==1
        if command==15:
            v=ct.cast(pointer,ct.POINTER(Variable)).contents
            v.value=options.get(v.key)
            if v.value is not None:seen.add(v.key.decode())
            return v.value is not None
        if command==17:ct.cast(pointer,ct.POINTER(ct.c_bool))[0]=False;return True
        if command==52:ct.cast(pointer,ct.POINTER(ct.c_uint))[0]=2;return True
        return command in (11,16,67)
    @Video
    def video(data,width,height,pitch):
        nonlocal video_count,crc,center
        if data and width==256 and height==384 and pitch>=1024:
            video_count+=1
            if frame==frames-1:
                pixels=ct.string_at(data,pitch*height)
                crc=zlib.crc32(pixels)
                center=[int.from_bytes(pixels[y*pitch+128*4:y*pitch+128*4+4],"little")&0xffffff for y in (96,288)]
                (result/"last-frame.xrgb").write_bytes(pixels)
    @Audio
    def audio(left,right):
        nonlocal audio_count,nonzero_samples
        audio_count+=1;nonzero_samples+=bool(left or right)
    @AudioBatch
    def audio_batch(data,count):
        nonlocal audio_count,nonzero_samples
        audio_count+=count
        if count:
            samples=ct.cast(data,ct.POINTER(ct.c_int16*(2*count))).contents
            nonzero_samples+=sum(x!=0 for x in samples)
        return count
    @Poll
    def poll():
        nonlocal polls
        polls+=1
    @Input
    def input_state(port,device,index,key):
        if schedule is not None:return schedule(fixture,frame,action,port,device,index,key)
        if port or device!=1 or index or action=="none":return 0
        if fixture=="example":
            return int((action=="write" and 80<=frame<82 and key==8) or
                       (130<=frame<132 and key in (0,8,10,11)))
        if fixture=="multi":
            return int(115<=frame<128 and key==(8 if action=="write" else 0))
        return int(fixture=="cartridge" and 115<=frame<128 and key==8)
    core=ct.CDLL(str(CORE))
    callbacks=list(zip(("retro_set_environment","retro_set_video_refresh","retro_set_audio_sample",
                              "retro_set_audio_sample_batch","retro_set_input_poll","retro_set_input_state"),
                             (environment,video,audio,audio_batch,poll,input_state)))
    def bind():
        for name,callback in callbacks:
            fn=getattr(core,name);fn.argtypes=[type(callback)];fn(callback)
    bind()
    core.retro_load_game.argtypes=[ct.POINTER(GameInfo)];core.retro_load_game.restype=ct.c_bool
    core.retro_get_memory_size.argtypes=[ct.c_uint];core.retro_get_memory_size.restype=ct.c_size_t
    core.retro_get_memory_data.argtypes=[ct.c_uint];core.retro_get_memory_data.restype=ct.c_void_p
    core.retro_serialize_size.restype=ct.c_size_t
    core.retro_serialize.argtypes=[ct.c_void_p,ct.c_size_t];core.retro_serialize.restype=ct.c_bool
    core.retro_unserialize.argtypes=[ct.c_void_p,ct.c_size_t];core.retro_unserialize.restype=ct.c_bool
    core.melondsds_dldi_close_v1.restype=ct.c_bool
    data=ct.create_string_buffer(rom.read_bytes())
    info=GameInfo(b"plump-local.nds",ct.cast(data,ct.c_void_p),len(data)-1,None)
    loaded=False;fields=None
    t=time.monotonic_ns()
    if init_probe is None:core.retro_init()
    else:init_probe(core,info)
    try:
        if failure_probe is not None:
            failure_probe(core, info)
            # Same host process and loaded DSO, full libretro retirement and
            # callback re-registration, as in the actual JNI reset path.
            core.retro_unload_game()
            core.retro_deinit()
            if retired_probe is not None:retired_probe(core)
            bind()
            core.retro_init()
        loaded=bool(core.retro_load_game(ct.byref(info)))
        if not loaded:raise RuntimeError("Pinned core refused licensed input")
        loaded_at=time.monotonic_ns();initial=status(core);sram=core.retro_get_memory_size(0)
        if sd:
            if initial["state"]!=2 or initial["image_bytes"]!=134217728 or initial["dldi_write_calls"]:
                raise RuntimeError("Missing ready bounded SD at load")
        elif initial["state"]!=0 or image.exists():
            raise RuntimeError("No-SD route opened DLDI storage")
        if sram_in is not None:
            data_in=owned(sram_in,build).read_bytes()
            memory=core.retro_get_memory_data(0)
            if not memory or len(data_in)!=sram:raise RuntimeError("Wrong restore SRAM length")
            ct.memmove(memory,data_in,sram)
            if ct.string_at(memory,sram)!=data_in:raise RuntimeError("Native restore mismatch")
        if mode=="cut-provision":
            # No close or publication. Controller must SIGKILL this exact process.
            print("PROVISION_CUT_AFTER_NATIVE_LOAD",flush=True)
            sys.stdin.read(1)
            raise RuntimeError("Expected process interruption")
        if loaded_probe is not None: loaded_probe(core)
        saved_state=None; before_rewind=None
        if session_probe is not None:
            total=0
            def run_frames(count,requested_action):
                nonlocal frame,frames,action,total
                if not 1<=count<=360:raise ValueError("Interactive frame segment out of bounds")
                frames=count;action=requested_action
                before_count=video_count
                for frame in range(count):core.retro_run()
                if video_count-before_count!=count:raise RuntimeError("Interactive guest frames missing")
                total+=count
                return (video_count,polls,audio_count,crc)
            session_probe(core,run_frames)
            frames=total
        for frame in range(frames if session_probe is None else 0):
            if rewind and frame==90:
                state_size=core.retro_serialize_size()
                if not 0<state_size<=64*1024*1024:raise RuntimeError("Unbounded serializer")
                saved_state=ct.create_string_buffer(state_size)
                if not core.retro_serialize(saved_state,state_size):raise RuntimeError("State capture refused")
                before_rewind=ct.string_at(core.retro_get_memory_data(0),sram)
            core.retro_run()
            if boundary_probe is not None: boundary_probe(core,frame+1)
        if rewind:
            assert saved_state is not None
            newer=ct.string_at(core.retro_get_memory_data(0),sram)
            if newer==before_rewind:raise RuntimeError("Guest write missing before rewind")
            if not core.retro_unserialize(saved_state,len(saved_state)):raise RuntimeError("State restore failed")
            older=ct.string_at(core.retro_get_memory_data(0),sram)
            if older!=before_rewind or older==newer:raise RuntimeError("Unexpected rewind behavior")
            for label,payload in (("before-state",before_rewind),("newer-native",newer),("after-state",older)):
                (result/(label+".bin")).write_bytes(payload)
            print("NATIVE_REWIND_CONFIRMED",len(saved_state),"bytes",hashlib.sha256(newer).hexdigest(),
                  hashlib.sha256(older).hexdigest(),flush=True)
        executed_at=time.monotonic_ns()
        if sram_out:
            memory=core.retro_get_memory_data(0)
            if not memory or sram<=0:raise RuntimeError("No native SRAM")
            (result/"sram.bin").write_bytes(ct.string_at(memory,sram))
        pre=status(core)
        state_size=core.retro_serialize_size() if frames else None
        if sd:
            closed=bool(core.melondsds_dldi_close_v1());post=status(core)
            fields=[post[k] for k in RECEIPT_KEYS]+[int(closed)]
        else:
            closed=None;post=status(core)
        closed_at=time.monotonic_ns()
    finally:
        if loaded:core.retro_unload_game()
        core.retro_deinit()
    if video_count!=frames or (frames and not polls):
        raise RuntimeError(f"Missing real rendered frames: {video_count}/{frames}")
    if sd:
        if image.resolve()!=image or image.stat().st_size!=134217728 or image.with_suffix(".bin.idx").exists():
            raise RuntimeError("Unexpected image size/sidecar")
        after=digest(image)
        (result/"receipt.txt").write_text(",".join(map(str,fields))+"\n")
    else:
        if any(p.is_file() and p.name.startswith("dldi_sd_card") for p in save.rglob("*")):
            raise RuntimeError("No-SD route created an image")
        after=None
    report={"fixture":fixture,"rom_sha256":expected,"core_sha256":CORE_SHA,"mode":mode,"action":action,
            "frames":video_count,"audio_samples":audio_count,"nonzero_audio_values":nonzero_samples,"input_polls":polls,"frame_crc":crc,"center_rgb":center,
            "image_before":before,"image_after":after,"sram_bytes":sram,"serializer_bytes":state_size,
            "initial":initial,"before_close":pre,"after_close":post,"close_returned":closed,
            "load_ms":(loaded_at-t)//1000000,"execution_ms":(executed_at-loaded_at)//1000000,
            "close_ms":(closed_at-executed_at)//1000000,"options_seen":sorted(seen)}
    (result/"result.json").write_text(json.dumps(report,indent=2,sort_keys=True)+"\n")
    print("E4L_REAL_NATIVE",json.dumps(report,sort_keys=True),flush=True)

if __name__=="__main__":main()
