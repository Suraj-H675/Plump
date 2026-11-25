#!/usr/bin/env python3
"""Independent read-only PCM/HBR/PLSV/selector audit for the licensed E4P fixture."""
import argparse
import hashlib
import struct
from pathlib import Path

ROM = "fb4a27fc4f26179ae6e6dcef28d028798f66c8d46ea6fe7684aca7e0759449f6"
A = "b4d4674129a630ac45507b62713dfdcbe70e70d42de945e32e18dfecb1f127bf"
B = "6fd2bc968e9507b0d854ca0980f83c9b603a6a1455d69607ad9e289ee645e07b"
C = "6fcbae83a708a9d0fe81e287de8001cb490422579e033df7df78024c9e27ae66"
CORES = {
    "x86_64": "80bd1ae5891c39915bfc79b5fea23ff8ff737215819e6a8e82745a47ffa1512c",
    "arm64-v8a": "49b428ed25528a1c67f8ade80097ba4cae217233a3da8beef98c6b77e08e4bbd",
}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def manifest(path, checksum):
    raw = path.read_bytes()
    lines = raw.splitlines(keepends=True)
    assert lines[-1].startswith(checksum.encode() + b"=")
    assert lines[-1].decode().strip().split("=", 1)[1] == sha(b"".join(lines[:-1]))
    fields = {}
    for line in lines[:-1]:
        if b"=" not in line:
            continue
        key, value = line.decode().strip().split("=", 1)
        assert key not in fields
        fields[key] = value
    return fields


def identity(fields):
    assert fields["rom_sha256"] == ROM
    assert fields["console"] == "ds"
    assert fields["core_id"] == "melonds-libretro-ds"
    assert fields["core_binary_sha256"] == CORES[fields["abi"]]
    assert fields["libretro_api"] == "1"
    assert fields.get("core_git_revision", fields.get("core_revision")) == "16f127dbb587a73371827ce79689c5d237c4b59b"
    assert fields.get("core_frontend_git_revision", fields.get("core_frontend_revision")) == "f394adbacb5722ee97c1b37c8064da9a25818310"


def pair(directory, fields):
    machine = (directory / "machine.bin").read_bytes()
    native = (directory / "native.bin").read_bytes()
    assert len(machine) == int(fields["machine_length"]) and sha(machine) == fields["machine_sha256"]
    assert len(native) == int(fields["native_length"]) and sha(native) == fields["native_sha256"]
    assert machine[:8] == b"MELN\x0e\x00\x00\x00"
    assert struct.unpack_from("<I", machine, 8)[0] == len(machine)
    sections = {}
    pos = 16
    while pos < len(machine):
        tag, size = struct.unpack_from("<4sI", machine, pos)
        assert tag not in sections and 16 <= size <= len(machine) - pos
        sections[tag] = machine[pos:pos + size]
        pos += size
    assert pos == len(machine)
    cart = sections[b"NDCS"]
    assert len(cart) == 61 + len(native)
    assert struct.unpack_from("<I", cart, 39)[0] == len(native)
    assert cart[43:43 + len(native)] == native
    ram = sections[b"NDSG"][20:20 + 4194304]
    assert len(ram) == 4194304
    return sha(native), sha(machine), sha(ram), struct.unpack_from("<I", sections[b"NDSG"], 16)[0]


def journal(directory):
    records = {}
    for p in sorted(directory.glob("*.sav")):
        data = p.read_bytes()
        magic, version, gen, size = struct.unpack_from(">IIQI", data)
        assert (magic, version, size) == (0x504c5356, 1, 8192)
        payload = data[84:]
        assert len(payload) == size and data[20:52].hex() == ROM and data[52:84].hex() == sha(payload)
        assert gen not in records
        records[gen] = sha(payload)
        print("PLSV", p.relative_to(directory.parent), "generation", gen, "step", payload[0x246], sha(payload))
    history=(directory/(ROM+".history")).read_bytes()
    assert len(history)==72 and history[:8]==b"PLHR\x00\x00\x00\x01"
    assert history[8:40].hex()==ROM and history[40:].hex()==sha(history[:40])
    return records


def verify(files):
    canon = journal(files / "nds-native-saves")
    assert canon == {1: A, 2: B}, canon
    slots = {}
    for p in sorted((files / "checkpoints").glob("slot-*")):
        f = manifest(p / "manifest.pcm", "manifest_sha256")
        identity(f)
        assert f["format"] == "2" and f["status"] == "committed"
        assert f["id"] == p.name[5:] and int(f["session_run_token"]) > 0 and int(f["capture_frame"]) > 0
        assert f["state_format"] == "MELN-14.0-DS-cartridge"
        n, m, ram, config = pair(p, f)
        slots[f["id"]] = (n, m, config)
        print("PCM", f["id"], "native generation", f["native_generation"], n, "machine", m, "ram", ram, "config", config)
    assert any(n == A and config == 0 for n, _, config in slots.values())
    found_c = False
    for p in sorted((files / "historical-branches").glob("branch-*")):
        f = manifest(p / "manifest.hbr", "manifest_sha256")
        identity(f)
        assert f["branch_id"] == p.name[7:] and f["status"] == "committed"
        n, m, ram, config = pair(p, f)
        assert slots[f["checkpoint_id"]] == (n, m, config)
        records = journal(p / "journal")
        assert records[1] == n
        if records.get(2) == C:
            found_c = True
            print("ISOLATED_C", f["branch_id"], C)
        else:
            print("PRESERVED_NON_C_BRANCH", f["branch_id"], "config", config)
    assert found_c
    selectors = []
    for p in (files / "active-timelines").glob("*.timeline"):
        f = manifest(p, "selector_sha256")
        identity(f)
        selectors.append(f)
    latest = max(selectors, key=lambda f: int(f["selector_generation"]))
    assert latest["status"] == "COMMITTED" and latest["timeline"] == "CANONICAL"
    assert latest["native_generation"] == "2" and latest["native_sha256"] == B
    print("LATEST_CANONICAL", latest["selector_generation"], B)
    receipts=[]
    for p in (files/"session-receipts").iterdir():
        if not p.is_file():continue
        body,digest=p.read_text().strip().rsplit("|",1)
        assert sha(body.encode())==digest
        magic,version,console,rom,state,generation=body.split("|")
        assert (magic,version,console,rom)==("PLUMP_SESSION_RECEIPT","1","DS",ROM)
        receipts.append((int(generation),state))
    assert receipts and max(receipts)[1]=="CLOSED"
    print("LATEST_SESSION_RECEIPT",max(receipts))
    print("PASS_INDEPENDENT_E4P_AUTHORITY_AUDIT")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("files", type=Path)
    args = parser.parse_args()
    verify(args.files)
