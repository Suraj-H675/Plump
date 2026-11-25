#!/usr/bin/env python3
"""Test the actual controller and its remote shell against a synthetic filesystem only."""
import contextlib
import io
import json
import os
from pathlib import Path
import runpy
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
MODULE = HERE / "p4-e4s-device-archive-gate.py"
DEVICE = "fixture-device-01"
OWNER = "01010101-2020-4000-8000-010101010101"
OTHER = "02020202-2020-4000-8000-020202020202"
NONCE = "03030303-2020-4000-8000-030303030303"

# Run the real shell ownership checks in a fake package sandbox. No real adb, Android
# data, game, ROM or USB device is accessible. Only the synthetic run-as package exists.
FAKE = r"""
import io, json, os, shlex, shutil, subprocess, sys, tarfile
from pathlib import Path
args = sys.argv[1:]
root = Path(os.environ["PLUMP_FAKE_HOME"])
with (root/"calls").open("a") as f: print(json.dumps(args), file=f)
if args[:2] != ["-s","fixture-device-01"]: sys.exit(2)
cmd, mode = args[2:], os.environ["PLUMP_FAKE_MODE"]
device = root/"package"
exchange = device/"cache/e4s-exchange"
if cmd == ["get-state"]:
    if mode in ("unknown","ambiguous"): sys.exit(1)
    print("offline" if mode == "offline" else "device")
elif cmd == ["get-serialno"]: print("another-device" if mode == "alias" else "fixture-device-01")
elif cmd == ["shell","getprop","ro.product.model"]: print("OTHER" if mode == "wrong-model" else "I2202")
elif cmd[:2] == ["shell","-T"] and len(cmd) == 3:
    args = shlex.split(cmd[2])
    if args[:4] != ["run-as","dev.plump.emulator.e4retention","sh","-c"] or len(args) != 5 or mode == "missing-package":
        sys.exit(3)
    body = args[4]
    if mode == "lost-poll" and "; ls ||" in body: sys.exit(1)
    if ((mode == "switch-poll" and "; ls ||" in body) or
        (mode in ("switch-capture","reused-marker") and "tar -cf" in body) or
        (mode == "switch-response" and "set -C;" in body)):
        # Even if the new installation has copied the old request and marker,
        # its replacement exchange directory is not the one originally verified.
        old = root/"original-exchange"
        exchange.rename(old)
        shutil.copytree(old, exchange)
        if mode != "reused-marker": (exchange/"owned").write_text(os.environ["PLUMP_FAKE_OTHER"])
    if mode in ("wrong-archive","duplicate-marker") and "tar -cf" in body:
        with tarfile.open(fileobj=sys.stdout.buffer, mode="w|") as tar:
            marker = os.environ["PLUMP_FAKE_OTHER" if mode == "wrong-archive" else "PLUMP_FAKE_OWNER"].encode()
            for _ in range(2 if mode == "duplicate-marker" else 1):
                m = tarfile.TarInfo("./cache/e4s-exchange/owned")
                m.size = len(marker); tar.addfile(m, io.BytesIO(marker))
        sys.exit(0)
    os.environ["PATH"] = str(root/"test-utils")
    result = subprocess.run(["/bin/sh","-c",body],cwd=device)
    sys.exit(result.returncode)
else: sys.exit(5)
"""


# Interleave replacement after stdin has been written to the old pinned exchange
# but before its ack can be renamed into visibility. Only synthetic files move.
FAKE_CAT = r"""
import os, shutil, sys
from pathlib import Path
if len(sys.argv)>1 or os.environ["PLUMP_FAKE_MODE"]!="switch-during-response":
    os.execv(os.environ["PLUMP_FAKE_CAT"], ["cat", *sys.argv[1:]])
sys.stdout.buffer.write(sys.stdin.buffer.read())
sys.stdout.buffer.flush()
root=Path(os.environ["PLUMP_FAKE_HOME"])
live=root/"package/cache/e4s-exchange"
old=root/"original-exchange"
live.rename(old)
shutil.copytree(old,live,ignore=shutil.ignore_patterns(".ack-*","ack-*"))
(live/"owned").write_text(os.environ["PLUMP_FAKE_OTHER"])
"""


class TargetTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.exchange = self.root/"package/cache/e4s-exchange"
        self.exchange.mkdir(parents=True)
        (self.root/"package/files").mkdir()
        (self.exchange/"owned").write_text(OWNER)
        self.log = self.root/"calls"
        self.log.touch()
        tools = self.root/"test-utils"
        tools.mkdir()
        for name in ("stat","tar","ls","sha256sum","mv"):
            (tools/name).symlink_to(shutil.which(name))
        interpreter = shutil.which("python3")
        cat = tools/"cat"
        cat.write_text("#!" + interpreter + "\n" + FAKE_CAT)
        cat.chmod(0o700)
        fake = self.root/"adb"
        fake.write_text("#!" + interpreter + "\n" + FAKE)
        fake.chmod(0o700)
        env = patch.dict(os.environ, {"PATH":str(self.root), "PLUMP_FAKE_HOME":str(self.root),
                                      "PLUMP_FAKE_MODE":"ok","PLUMP_FAKE_OWNER":OWNER,"PLUMP_FAKE_CAT":shutil.which("cat"),
                                      "PLUMP_FAKE_OTHER":OTHER,"ANDROID_SERIAL":"never-use-the-default"})
        env.start(); self.addCleanup(env.stop)
        self.module = runpy.run_path(str(MODULE))
        self.loss = self.module["TargetLost"]
        self.refusal = self.module["S"]["Refusal"]
        self.base = self.root/"output/requests"
        self.module["S"]["OWNED"] = self.root/"output"
        self.ack_name=f"ack-{NONCE}.json"

    def calls(self):
        return [json.loads(l) for l in self.log.read_text().splitlines()]

    def controller(self, *options, seconds=0):
        argv=[str(MODULE),str(self.base),"--seconds",str(seconds),*options]
        with patch.object(sys,"argv",argv):
            self.module["main"]()

    def test_requires_explicit_valid_operator_inputs(self):
        for options in ((),("--device",DEVICE),("--run-id",OWNER)):
            with self.subTest(options=options), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                self.controller(*options)
        for device,owner in (("",OWNER),("-d",OWNER),("two devices",OWNER),(DEVICE,"bad")):
            with self.subTest(device=device,owner=owner),self.assertRaises(self.refusal):
                self.module["verify_target"](device,owner)
        self.assertEqual(self.calls(),[])
        self.assertFalse(self.base.parent.exists())

    def test_unverified_target_never_starts(self):
        for mode,count in (("unknown",1),("ambiguous",1),("offline",1),("alias",2),
                           ("wrong-model",3),("missing-package",4),("wrong-owner",4)):
            self.log.write_text("")
            if mode=="wrong-owner": (self.exchange/"owned").write_text(OTHER)
            with self.subTest(mode=mode),patch.dict(os.environ,{"PLUMP_FAKE_MODE":mode}):
                with self.assertRaises((self.loss,self.refusal)):
                    self.controller("--device",DEVICE,"--run-id",OWNER)
            self.assertEqual(len(self.calls()),count)
            self.assertTrue(all(cmd[:2]==["-s",DEVICE] for cmd in self.calls()))
            self.assertFalse(self.base.parent.exists())

    def test_controller_stops_on_replacement_or_disconnected_poll(self):
        for mode in ("lost-poll","switch-poll"):
            with self.subTest(mode=mode),patch.dict(os.environ,{"PLUMP_FAKE_MODE":mode}):
                with self.assertRaises(self.loss):
                    self.controller("--device",DEVICE,"--run-id",OWNER,seconds=2)
            self.assertEqual(list(self.base.iterdir()),[])
            self.base.rmdir()
            self.assertFalse((self.exchange/self.ack_name).exists())

    def target(self):
        return self.module["verify_target"](DEVICE,OWNER)

    def test_capture_rejects_new_instance_even_if_owner_was_copied(self):
        target=self.target(); out=self.root/"before.tar.gz"
        with patch.dict(os.environ,{"PLUMP_FAKE_MODE":"reused-marker"}),self.assertRaises(self.loss):
            self.module["archive"](target,out)
        self.assertEqual((self.exchange/"owned").read_text(),OWNER)
        self.assertFalse(out.exists())
        self.assertEqual(list(self.root.glob(".capture-*")),[])

    def test_captured_marker_must_be_unique_and_match(self):
        target=self.target(); out=self.root/"before.tar.gz"
        for mode in ("wrong-archive","duplicate-marker"):
            with self.subTest(mode=mode),patch.dict(os.environ,{"PLUMP_FAKE_MODE":mode}),self.assertRaises(self.loss):
                self.module["archive"](target,out)
            self.assertFalse(out.exists())
            self.assertEqual(list(self.root.glob(".capture-*")),[])

    def transaction(self, mode, *, refuse=False):
        # Use the real request/archive/inventory/ack path. Only the independently
        # exercised checkpoint planner is replaced by a deterministic bounded plan.
        funcs=self.module["S"]
        api=self.module
        target=self.target()
        self.base.mkdir(parents=True)
        rom=next(iter(api["ROM_FILES"].values())); native="a"*64
        inventory={k:v for k,v in funcs["tree"](self.root/"package").items() if api["stable"](k)}
        req={"nonce":NONCE,"rom":rom,"cap":3,"inventory":inventory,"replacement":None,"pin":None}
        (self.exchange/f"req-{NONCE}.json").write_text(json.dumps(req))
        slots={str(i):{"id":str(i),"rom_sha256":rom,"kind":"auto","native_generation":1,
                       "native_sha256":native,"protection":["replay receipt"],"eligible":True}
               for i in range(3)}
        plan={"slots":slots,"native":{rom:{"1":native}},"budget_satisfied":not refuse}
        with patch.dict(os.environ,{"PLUMP_FAKE_MODE":mode}), patch.dict(funcs,{"inspect":lambda *a,**kw:plan}):
            api["handle"](target,self.base,NONCE)
        return self.base/NONCE/"approval.json"

    def test_replaced_before_archive_never_gets_data_or_reply(self):
        with self.assertRaises(self.loss):self.transaction("switch-capture")
        self.assertFalse((self.base/NONCE/"before.tar.gz").exists())
        self.assertFalse((self.base/NONCE/"approval.json").exists())
        self.assertFalse((self.exchange/self.ack_name).exists())

    def test_replacement_after_inventory_receives_no_ack_or_admission(self):
        with self.assertRaises(self.loss):self.transaction("switch-response")
        self.assertTrue((self.base/NONCE/"verified-inventory.json").is_file())
        self.assertFalse((self.base/NONCE/"approval.json").exists())
        self.assertFalse((self.exchange/self.ack_name).exists())
        self.assertFalse((self.exchange/f".ack-{NONCE}.tmp").exists())
        self.assertFalse((self.root/"original-exchange"/self.ack_name).exists())

    def test_run_switch_during_ack_never_publishes_to_old_or_new_run(self):
        with self.assertRaises(self.loss):self.transaction("switch-during-response")
        self.assertTrue((self.base/NONCE/"verified-inventory.json").is_file())
        self.assertFalse((self.base/NONCE/"approval.json").exists())
        self.assertFalse((self.exchange/self.ack_name).exists())
        self.assertFalse((self.exchange/f".ack-{NONCE}.tmp").exists())
        self.assertFalse((self.root/"original-exchange"/self.ack_name).exists())

    def test_replacement_does_not_get_a_negative_ack_either(self):
        with contextlib.redirect_stdout(io.StringIO()),self.assertRaises(self.loss):
            self.transaction("switch-response",refuse=True)
        self.assertFalse((self.base/NONCE/"approval.json").exists())
        self.assertFalse((self.exchange/self.ack_name).exists())

    def test_matching_original_run_receives_verified_ack(self):
        with contextlib.redirect_stdout(io.StringIO()):result=self.transaction("ok")
        remote=json.loads((self.exchange/self.ack_name).read_text())
        self.assertTrue(remote["approved"])
        self.assertEqual(remote,json.loads(result.read_text()))
        self.assertEqual(remote["nonce"],NONCE)
        self.assertTrue(all(cmd[:2]==["-s",DEVICE] for cmd in self.calls()))


if __name__=="__main__":
    unittest.main()
