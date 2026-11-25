#!/usr/bin/env python3
"""Read-only verification of E4Q fixture authorities and checkpoint dependencies."""
import argparse
import collections
import json
import runpy
import struct
from pathlib import Path

p = runpy.run_path(str(Path(__file__).with_name("verify-p4-e4p-evidence.py")))
sha, manifest, pair = (p[k] for k in ("sha", "manifest", "pair"))
ALPHA, A, B, C, CORES = (p[k] for k in ("ROM", "A", "B", "C", "CORES"))
BETA = "208b0e263da0c6820175b871c39bdcb2e331390cf5725a821218b8f0d03d1a02"
DAMAGED = "996b9e1c-a273-44ba-a490-7b26c2aec28b"


def identity(f):
    assert f["rom_sha256"] in (ALPHA, BETA)
    assert (f["console"], f["core_id"], f["libretro_api"]) == ("ds", "melonds-libretro-ds", "1")
    assert f["core_binary_sha256"] == CORES[f["abi"]]
    assert f.get("core_git_revision", f.get("core_revision")) == "16f127dbb587a73371827ce79689c5d237c4b59b"
    assert f.get("core_frontend_git_revision", f.get("core_frontend_revision")) == "f394adbacb5722ee97c1b37c8064da9a25818310"


def journal(directory, rom):
    records = {}
    for path in sorted(directory.glob(rom + ".*.sav")):
        raw = path.read_bytes()
        magic, version, gen, size = struct.unpack_from(">IIQI", raw)
        payload = raw[84:]
        assert (magic, version, size) == (0x504c5356, 1, 8192)
        assert len(payload) == size and raw[20:52].hex() == rom and raw[52:84].hex() == sha(payload)
        assert gen not in records
        records[gen] = sha(payload)
        print("PLSV", str(path), gen, payload[0x246], sha(payload))
    history = (directory / (rom + ".history")).read_bytes()
    assert len(history) == 72 and history[:8] == b"PLHR\x00\x00\x00\x01"
    assert history[8:40].hex() == rom and history[40:].hex() == sha(history[:40])
    return records


def verify(files, device):
    canon = {rom: journal(files / "nds-native-saves", rom) for rom in (ALPHA, BETA)}
    assert canon[ALPHA] == {1: A, 2: B}
    assert canon[BETA] == {1: A if device else B}
    slots, pending, damaged, branches = {}, [], [], {}
    for path in sorted((files / "checkpoints").iterdir()):
        if not path.is_dir():
            continue
        f = manifest(path / "manifest.pcm", "manifest_sha256")
        identity(f)
        assert f["format"] == "2" and f["status"] == "committed"
        assert f["branch_id"] == "canonical" and f["kind"] in ("auto", "manual")
        assert f["state_format"] == "MELN-14.0-DS-cartridge"
        assert int(f["session_run_token"]) > 0 and int(f["capture_frame"]) > 0
        assert f["session_id"]
        assert sha((path / "native.bin").read_bytes()) == f["native_sha256"]
        if device and f["id"] == DAMAGED:
            assert path.name == "slot-" + DAMAGED
            original = files.parent.parent / "damaged-original-machine.bin"
            # Preserve the entire undamaged original outside the device tree.
            original = files.parent.parent.parent / original.name if not original.exists() else original
            evidence = files.parent.parent
            if not (evidence / "damaged-original-machine.bin").exists():
                evidence = evidence.parent
            original = evidence / "damaged-original-machine.bin"
            assert sha(original.read_bytes()) == f["machine_sha256"]
            raw = (path / "machine.bin").read_bytes()
            assert raw == b"\x00" + original.read_bytes()[1:]
            damaged.append(f["id"])
            print("DAMAGED", f["id"], sha(raw), "original", f["machine_sha256"])
            continue
        n, m, ram, config = pair(path, f)
        replay = path / "replay.ok"
        if replay.exists():
            body = "|".join(("PLUMP_REPLAY_1", f["id"], f["core_binary_sha256"], m, n))
            assert replay.read_text() == body + "|" + sha(body.encode()) + "\n"
        record = dict(id=f["id"], rom=f["rom_sha256"], generation=int(f["generation"]),
                      native_generation=int(f["native_generation"]), native_sha=n,
                      machine_sha=m, ram_sha=ram, frame=int(f["capture_frame"]),
                      kind=f["kind"], replay=replay.exists(), session=f["session_id"])
        if path.name.startswith(".pending-"):
            assert path.name == ".pending-" + f["id"]
            pending.append(record)
            print("UNPUBLISHED", json.dumps(record, sort_keys=True))
        else:
            assert path.name == "slot-" + f["id"]
            assert f["id"] not in slots
            slots[f["id"]] = record
            print("CHECKPOINT", json.dumps(record, sort_keys=True))
    assert len(pending) == (1 if device else 0) and len(damaged) == (1 if device else 0)
    for path in sorted((files / "historical-branches").glob("branch-*")):
        f = manifest(path / "manifest.hbr", "manifest_sha256")
        identity(f)
        n, m, ram, config = pair(path, f)
        source = slots[f["checkpoint_id"]]
        assert (n, m, ram) == (source["native_sha"], source["machine_sha"], source["ram_sha"])
        assert f["status"] == "committed" and path.name == "branch-" + f["branch_id"]
        records = journal(path / "journal", f["rom_sha256"])
        assert records[1] == n
        branches[f["branch_id"]] = records
        print("DEPENDENCY", f["branch_id"], "source", source["id"], "journal", records)
    assert branches
    if device:
        assert list(branches.values()) == [{1: A, 2: C}]
    selectors = collections.defaultdict(list)
    for path in (files / "active-timelines").glob("*.timeline"):
        f = manifest(path, "selector_sha256")
        identity(f)
        selectors[f["rom_sha256"]].append(f)
    for rom, records in selectors.items():
        f = max(records, key=lambda x: int(x["selector_generation"]))
        assert f["status"] == "COMMITTED"
        journal_records = canon[rom] if f["timeline"] == "CANONICAL" else branches[f["branch_id"]]
        assert (int(f["native_generation"]), f["native_sha256"]) == max(journal_records.items())
        if device:
            assert f["timeline"] == "CANONICAL"
        print("LATEST_SELECTOR", rom, f["timeline"], f["selector_generation"], f["native_generation"], f["native_sha256"])
        if f["coherent_checkpoint_id"] != "-":
            assert f["coherent_checkpoint_id"] in slots
            print("SELECTOR_DEPENDENCY", f["coherent_checkpoint_id"])
        eligible = sorted((r for r in slots.values() if r["rom"] == rom and
                           (r["native_generation"], r["native_sha"]) == max(canon[rom].items())),
                          key=lambda r: r["generation"], reverse=True)
        print("EXACT_CANONICAL_CANDIDATES", rom, [r["id"] for r in eligible])
    assert set(selectors) == {ALPHA, BETA}
    receipts = collections.defaultdict(list)
    for path in (files / "session-receipts").iterdir():
        if not path.is_file():
            continue
        body, digest = path.read_text().strip().rsplit("|", 1)
        assert sha(body.encode()) == digest
        magic, version, console, rom, state, generation = body.split("|")
        assert (magic, version, console) == ("PLUMP_SESSION_RECEIPT", "1", "DS")
        assert rom in canon
        receipts[rom].append((int(generation), state))
    assert set(receipts) == {ALPHA, BETA}
    for rom, r in receipts.items():
        assert max(r)[1] == "CLOSED"
        print("LATEST_RECEIPT", rom, max(r))
    print("COUNTS", len(slots), "valid", len(pending), "pending", len(damaged), "damaged",
          sum(r["replay"] for r in slots.values()), "replayed", collections.Counter(r["kind"] for r in slots.values()))
    print("PASS_INDEPENDENT_E4Q_AUTHORITY_AUDIT")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("files", type=Path)
    parser.add_argument("--device", action="store_true")
    args = parser.parse_args()
    verify(args.files, args.device)
