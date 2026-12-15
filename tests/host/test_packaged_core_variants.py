"""Production output selection tests. Host-only: no SDK, signing keys, or game data."""
import importlib.util
import json
import stat
import struct
import subprocess
import tempfile
import warnings
import unittest
from pathlib import Path
from unittest.mock import patch
from zipfile import ZipFile, ZipInfo


HOSTS = ("libplump_host.so", "libplump_ds_host.so")


def elf(label):
    # Synthetic ELF64/AArch64 with two load descriptors, not runnable code.
    payload = label.encode()
    header = bytearray(64 + 2 * 56)
    header[:7] = b"\x7fELF\x02\x01\x01"
    struct.pack_into("<HHI", header, 16, 3, 183, 1)
    struct.pack_into("<Q", header, 32, 64)  # e_phoff
    struct.pack_into("<HHH", header, 52, 64, 56, 2)  # e_ehsize, e_phentsize, e_phnum
    size = len(header) + len(payload)
    struct.pack_into("<IIQQQQQQ", header, 64, 1, 5, 0, 0, 0, size, size, 16384)
    offset = len(header)
    struct.pack_into("<IIQQQQQQ", header, 120, 1, 6, offset, 32768 + offset, 0,
                     len(payload), len(payload), 16384)
    return bytes(header) + payload

SCRIPT = Path(__file__).resolve().parents[2] / "scripts/test-p4-c-packaged-core-identity.py"
SPEC = importlib.util.spec_from_file_location("packaged_identity", SCRIPT)
verifier = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(verifier)


def backup_dumps(*, debug):
    manifest = (
        '  E: manifest (line=1)\n'
        '    E: application (line=11)\n'
        '      A: android:extractNativeLibs(0x010104ea)=(type 0x12)0xffffffff\n'
        '      A: android:allowBackup(0x01010280)=(type 0x12)0x0\n'
        '      A: android:fullBackupContent(0x010104eb)=@0x7f020000\n'
        '      A: android:dataExtractionRules(0x0101063e)=@0x7f020001\n'
    )
    if debug:
        manifest += '      A: android:debuggable(0x0101000f)=(type 0x12)0xffffffff\n'
    resources = (
        '    type 1 configCount=1 entryCount=2\n'
        '      spec resource 0x7f020000 dev.plump.emulator:xml/backup_exclusions: flags=0x00000000\n'
        '      spec resource 0x7f020001 dev.plump.emulator:xml/data_extraction_rules: flags=0x00000000\n'
        '      config (default):\n'
        '        resource 0x7f020000 dev.plump.emulator:xml/backup_exclusions: t=0x03 d=0x00000001\n'
        '          (string8) "res/Dw.xml"\n'
        '        resource 0x7f020001 dev.plump.emulator:xml/data_extraction_rules: t=0x03 d=0x00000000\n'
        '          (string8) "res/4j.xml"\n'
    )
    exclude = ('E: exclude (line=4)\n', '  A: domain="root" (Raw: "root")\n',
               '  A: path="." (Raw: ".")\n')
    legacy = 'E: full-backup-content (line=2)\n' + ''.join('  ' + line for line in exclude)
    modern = ('E: data-extraction-rules (line=2)\n' +
              ''.join(f'  E: {transport} (line=3)\n' + ''.join('    ' + line for line in exclude)
                      for transport in ('cloud-backup', 'device-transfer')))
    return manifest, resources, legacy, modern


class AppSourceProvenance(unittest.TestCase):
    REV = "1" * 40
    NAME = "dev.plump.emulator:string/plump_app_source_revision"

    def dump(self, revision=None, config="(default)", code="t=0x03", kind="8"):
        return (f"      spec resource 0x7f080001 {self.NAME}: flags=0x00000000\n"
                f"      config {config}:\n"
                f"        resource 0x7f080001 {self.NAME}: {code} d=0x00000027 (s=0x0008 r=0x00)\n"
                f'          (string{kind}) "git-{self.REV if revision is None else revision}"\n')

    def checkout(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name).resolve()

        def git(*args):
            return subprocess.check_output(
                ["git", "-C", str(root), "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                 "-c", "commit.gpgSign=false", "-c", "core.hooksPath=/dev/null", *args], text=True).strip()

        git("init", "-q")
        (root / ".gitignore").write_text("app/build/\napp/src/main/jniLibs/\nlocal.properties\n")
        (root / "tracked").write_text("original\n")
        (root / "app/src/main").mkdir(parents=True)
        (root / "app/src/main/fixture").write_text("app-shaped Git inventory\n")
        git("add", ".gitignore", "tracked", "app/src/main/fixture")
        git("commit", "-qm", "synthetic source")
        return root, git, git("rev-parse", "HEAD"), git("rev-parse", "HEAD^{tree}")

    def test_fresh_exact_commit_and_tree_required(self):
        root, _, revision, tree = self.checkout()
        with patch.object(verifier, "REPO", root):
            self.assertEqual(verifier.require_app_source(revision, assembled=False), tree)
            for invalid in ("", "0" * 40, "A" * 40, "f" * 40):
                with self.subTest(invalid=invalid), self.assertRaises(verifier.VerificationError):
                    verifier.require_app_source(invalid, assembled=False)

    def test_dirty_or_locally_hidden_source_is_refused(self):
        root, git, revision, _ = self.checkout()
        with patch.object(verifier, "REPO", root):
            git("update-index", "--assume-unchanged", "tracked")
            (root / "tracked").write_text("same-size\n")
            self.assertEqual(git("status", "--porcelain"), "")
            with self.assertRaisesRegex(verifier.VerificationError, "hidden"):
                verifier.require_app_source(revision, assembled=False)
            git("update-index", "--no-assume-unchanged", "tracked")
            with self.assertRaisesRegex(verifier.VerificationError, "tracked changes"):
                verifier.require_app_source(revision, assembled=False)

    def test_checkout_reads_blob_even_when_status_claims_clean(self):
        root, _, revision, _ = self.checkout()
        (root / "tracked").write_text("same-size\n")
        actual = subprocess.check_output

        def hide_status(args, *pos, **kwargs):
            if "status" in args:
                return b""
            return actual(args, *pos, **kwargs)

        with patch.object(verifier, "REPO", root), patch.object(verifier.subprocess, "check_output", hide_status):
            with self.assertRaisesRegex(verifier.VerificationError, "differs from the Git tree"):
                verifier.require_app_source(revision, assembled=False)

    def test_existing_untracked_or_ignored_input_refuses_fresh_checkout(self):
        root, _, revision, _ = self.checkout()
        for name in ("injected", "local.properties", "app/build/old-output"):
            with self.subTest(name=name), patch.object(verifier, "REPO", root):
                child = root / name
                child.parent.mkdir(parents=True, exist_ok=True)
                child.write_text("stale fixture")
                with self.assertRaisesRegex(verifier.VerificationError, "unexpected untracked or ignored"):
                    verifier.require_app_source(revision, assembled=False)
                child.unlink()

    def test_only_exact_generated_native_inventory_is_allowed_later(self):
        root, _, revision, tree = self.checkout()
        abi = root / "app/src/main/jniLibs/arm64-v8a"
        abi.mkdir(parents=True)
        with patch.object(verifier, "REPO", root):
            with self.assertRaisesRegex(verifier.VerificationError, "native inputs"):
                verifier.require_app_source(revision, assembled=True)
            for _, name, _ in verifier.CORES:
                (abi / name).write_bytes(b"synthetic; digest checked by package verifier separately")
            self.assertEqual(verifier.require_app_source(revision, assembled=True), tree)
            extra = abi / "misplaced.so"
            extra.write_bytes(b"extra")
            with self.assertRaisesRegex(verifier.VerificationError, "native inputs"):
                verifier.require_app_source(revision, assembled=True)
            extra.unlink()
            alias = abi / verifier.CORES[0][1]
            alias.unlink()
            alias.symlink_to(root / "tracked")
            with self.assertRaisesRegex(verifier.VerificationError, "symlink"):
                verifier.require_app_source(revision, assembled=True)

    def test_postbuild_source_rejects_root_problems_report(self):
        root, _, revision, _ = self.checkout()
        abi = root / "app/src/main/jniLibs/arm64-v8a"
        abi.mkdir(parents=True)
        for _, name, _ in verifier.CORES:
            (abi / name).write_bytes(b"synthetic core")
        report = root / "build/reports/problems/problems-report.html"
        report.parent.mkdir(parents=True)
        report.write_text("<html>synthetic optional Gradle output</html>")
        with patch.object(verifier, "REPO", root):
            with self.assertRaisesRegex(verifier.VerificationError, "unexpected untracked or ignored"):
                verifier.require_app_source(revision, assembled=True)

    def test_single_literal_default_string_with_exact_revision(self):
        for kind in ("8", "16"):
            verifier.require_packaged_app_source(self.dump(kind=kind), self.REV)
        cases = (self.dump(revision="2" * 40), "", self.dump(config="en-rIN"),
                 self.dump(code="t=0x01"), self.dump() * 2,
                 self.dump().replace(self.NAME, "other:" + self.NAME.split(":", 1)[1]),
                 self.dump().replace('git-', ''), self.dump().replace("resource 0x7f080001", "resource 0x7f080002", 1))
        for bad in cases:
            with self.subTest(bad=bad), self.assertRaises(verifier.VerificationError):
                verifier.require_packaged_app_source(bad, self.REV)

    def test_receipt_requires_both_exact_same_files_at_the_end(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            artifacts = {}
            for kind in ("debug", "release"):
                apk = root / f"{kind}.apk-fixture"
                apk.write_bytes(kind.encode("ascii"))
                artifacts[kind] = (apk, verifier.sha256(apk.read_bytes()))
            with self.assertRaisesRegex(verifier.VerificationError, "both production variants"):
                verifier.app_source_receipt(self.REV, "2" * 40, {"debug": artifacts["debug"]})
            receipt = verifier.app_source_receipt(self.REV, "2" * 40, artifacts)
            self.assertEqual(receipt["appSourceRevision"], self.REV)
            self.assertEqual(receipt["gitTree"], "2" * 40)
            self.assertEqual(receipt["apkSha256"]["productionDebug"], artifacts["debug"][1])
            self.assertEqual(receipt["apkSha256"]["productionRelease"], artifacts["release"][1])
            artifacts["release"][0].write_bytes(b"changed")
            with self.assertRaisesRegex(verifier.VerificationError, "changed"):
                verifier.app_source_receipt(self.REV, "2" * 40, artifacts)


class LoadSegmentExtents(unittest.TestCase):
    def second_load(self, *, offset=None, file_size=None, memory_size=None):
        data = bytearray(elf("segment metadata only"))
        original_size = len(data) - 176
        if offset is None:
            offset = 176
        if file_size is None:
            file_size = original_size
        if memory_size is None:
            memory_size = original_size
        struct.pack_into("<IIQQQQQQ", data, 120, 1, 6, offset, 32768 + offset, 0,
                         file_size, memory_size, 16384)
        return bytes(data)

    def test_second_aligned_load_must_fit_the_file(self):
        file_length = len(elf("segment metadata only"))
        for fault, data in (
            ("one byte missing at end", self.second_load(file_size=file_length - 176 + 1, memory_size=file_length)),
            ("nonempty range starts at EOF", self.second_load(offset=file_length, file_size=1)),
        ):
            with self.subTest(fault=fault), self.assertRaisesRegex(verifier.VerificationError, r"PT_LOAD 1.*file bounds"):
                verifier.require_16k_load_alignment("synthetic ELF", data)

    def test_second_aligned_load_cannot_put_more_bytes_in_file_than_memory(self):
        with self.assertRaisesRegex(verifier.VerificationError, r"PT_LOAD 1.*memory size"):
            verifier.require_16k_load_alignment("synthetic ELF", self.second_load(memory_size=1))

    def test_memory_extent_can_extend_past_file_extent(self):
        file_length = len(elf("segment metadata only"))
        for data in (self.second_load(memory_size=16384),
                     self.second_load(offset=file_length, file_size=0, memory_size=16384)):
            verifier.require_16k_load_alignment("synthetic ELF", data)


class ProductionVariants(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.build = self.root / "app/build"
        self.metadata = {}
        self.apks = {}
        for kind in ("debug", "release"):
            cap = kind.capitalize()
            role = f"Production{cap}"
            variant = f"production{cap}"
            directory = self.build / "outputs/apk/production" / kind
            directory.mkdir(parents=True)
            # Both ordinary signed debug and unsigned qualification naming are valid;
            # choose the output recorded by Gradle, not assumptions about signing.
            name = f"app-production-{kind}{'-unsigned' if kind == 'release' else ''}.apk"
            self.apks[kind] = directory / name
            files = {filename: elf(kind + filename)
                     for filename in HOSTS + tuple(row[1] for row in verifier.CORES)}
            with ZipFile(self.apks[kind], "w") as archive:
                for filename, payload in files.items():
                    archive.writestr("lib/arm64-v8a/" + filename, payload)
            meta = {"version": 3, "applicationId": "dev.plump.emulator", "variantName": variant,
                    "artifactType": {"type": "APK", "kind": "Directory"},
                    "elements": [{"type": "SINGLE", "filters": [], "outputFile": name}]}
            self.metadata[kind] = directory / "output-metadata.json"
            self.metadata[kind].write_text(json.dumps(meta))
            javac = self.build / f"intermediates/javac/{variant}/compile{role}JavaWithJavac/classes"
            identity = javac / "dev/plump/emulator/PinnedCheckpointIdentity.class"
            identity.parent.mkdir(parents=True)
            identity.write_bytes(kind.encode())
            stripped = self.build / f"intermediates/stripped_native_libs/{variant}/strip{role}DebugSymbols/out/lib/arm64-v8a"
            stripped.mkdir(parents=True)
            for filename, payload in files.items():
                (stripped / filename).write_bytes(payload)

    def outputs(self, kind="debug", requested=None):
        return verifier.production_outputs(self.build, kind, requested)

    def test_exact_apk_javac_and_stripped_per_build_type(self):
        for kind in ("debug", "release"):
            with self.subTest(kind=kind):
                apk, classes, stripped = self.outputs(kind)
                self.assertEqual(apk, self.apks[kind])
                variant = "production" + kind.capitalize()
                self.assertIn(variant, classes.parts)
                self.assertIn(variant, stripped.parts)
                self.assertEqual((classes / "dev/plump/emulator/PinnedCheckpointIdentity.class").read_bytes(), kind.encode())

    def test_explicit_copy_must_match_the_actual_output(self):
        copy = self.root / "archived.apk"
        copy.write_bytes(self.apks["debug"].read_bytes())
        self.assertEqual(self.outputs(requested=copy)[0], self.apks["debug"])
        self.assertEqual(self.outputs(requested=self.apks["debug"])[0], self.apks["debug"])
        for foreign in (self.apks["release"], self.root / "absent.apk"):
            with self.subTest(foreign=foreign.name), self.assertRaises(verifier.VerificationError):
                self.outputs(requested=foreign)

    def test_same_variant_metadata_cannot_select_stale_or_multiple_outputs(self):
        path = self.metadata["debug"]
        pristine = json.loads(path.read_text())
        for fields in ({"variantName": "e3testDebug"}, {"applicationId": "dev.plump.emulator.e3test"},
                       {"version": 99}, {"artifactType": {"type": "BUNDLE"}},
                       {"elements": []}, {"elements": pristine["elements"] * 2},
                       {"elements": [dict(pristine["elements"][0], filters=[{"value": "x86"}])]},
                       {"elements": [dict(pristine["elements"][0], outputFile="../release/app.apk")]}):
            with self.subTest(fields=fields), self.assertRaises(verifier.VerificationError):
                path.write_text(json.dumps(dict(pristine, **fields)))
                self.outputs()
        path.write_text(json.dumps(pristine))
        (path.parent / "stale.apk").write_bytes(b"leftover")
        with self.assertRaises(verifier.VerificationError):
            self.outputs(requested=self.apks["debug"])

    def test_missing_outputs_do_not_fall_back_to_another_variant(self):
        apk, classes, stripped = self.outputs("release")
        stripped.rename(stripped.with_name("absent"))
        with self.assertRaises(verifier.VerificationError):
            self.outputs("release")
        stripped.with_name("absent").rename(stripped)
        (classes / "dev/plump/emulator/PinnedCheckpointIdentity.class").unlink()
        with self.assertRaises(verifier.VerificationError):
            self.outputs("release")
        self.metadata["debug"].unlink()
        with self.assertRaises(verifier.VerificationError):
            self.outputs("debug", self.apks["debug"])

    def test_symlinked_directories_and_files_cannot_supply_variant_evidence(self):
        for kind in ("debug", "release"):
            apk, classes, stripped = self.outputs(kind)
            for path in (self.build, self.metadata[kind].parent, self.metadata[kind], apk, classes,
                         classes / "dev/plump", classes / "dev/plump/emulator/PinnedCheckpointIdentity.class",
                         stripped.parent, stripped, *(stripped / n for n in HOSTS),
                         *(stripped / item[1] for item in verifier.CORES)):
                with self.subTest(kind=kind, alias=path.relative_to(self.root)):
                    foreign = self.root / "foreign"
                    path.rename(foreign)
                    path.symlink_to(foreign, target_is_directory=foreign.is_dir())
                    try:
                        with self.assertRaises(verifier.VerificationError):
                            self.outputs(kind)
                    finally:
                        path.unlink()
                        foreign.rename(path)

    def test_nonregular_leaf_or_ambiguous_metadata_is_rejected(self):
        path = self.metadata["debug"]
        original = path.read_text()
        for invalid in ("not JSON", "null", '[]', original.replace('"version": 3', '"version": 2, "version": 3'),
                        original.replace('"kind": "Directory"', '"kind": "File"')):
            with self.subTest(meta=invalid[:20]), self.assertRaises(verifier.VerificationError):
                path.write_text(invalid)
                self.outputs()
        path.write_text(original)
        _, _, stripped = self.outputs()
        stray = stripped.parent / "x86_64"
        stray.mkdir()
        with self.assertRaises(verifier.VerificationError):
            self.outputs()
        stray.rmdir()
        stray = stripped / "stale.so"
        stray.write_bytes(elf("old"))
        with self.assertRaises(verifier.VerificationError):
            self.outputs()
        stray.unlink()
        regular = stripped / HOSTS[0]
        regular.unlink()
        regular.mkdir()
        with self.assertRaises(verifier.VerificationError):
            self.outputs()

    def test_native_zip_inventory_and_architecture_fail_before_the_historical_pin(self):
        for kind in ("debug", "release"):
            apk, _, stripped = self.outputs(kind)
            with ZipFile(apk) as z:
                rows = [(n, z.read(n)) for n in z.namelist()]
            first, data = rows[0]
            wrong_machine = bytearray(data)
            struct.pack_into("<H", wrong_machine, 18, 62)  # x86-64 mislabeled as ARM64
            badging = "package: name='dev.plump.emulator' versionCode='8'\nlaunchable-activity: name='dev.plump.emulator.MainActivity'\n"
            manifest = "A: android:extractNativeLibs(0x010104ea)=(type 0x12)0xffffffff"
            if kind == "debug":
                manifest += "\nA: android:debuggable(0x0101000f)=(type 0x12)0xffffffff"
            symbolic = ZipInfo(first)
            symbolic.create_system = 3
            symbolic.external_attr = (stat.S_IFLNK | 0o777) << 16
            tests = (("missing host", rows[1:]), ("missing core", rows[:-1]),
                     ("symlink entry", [(symbolic, data), *rows[1:]]),
                     ("duplicate", [*rows, rows[0]]), ("added library", [*rows, ("lib/arm64-v8a/extra.so", data)]),
                     ("second ABI", [*rows, ("lib/x86_64/extra.so", data)]),
                     ("extra native outside lib", [*rows, ("assets/extra.so", data)]),
                     ("mislabeled ELF", [(first, bytes(wrong_machine)), *rows[1:]]),
                     ("stale valid host ELF", [(first, data + b"foreign"), *rows[1:]]))
            for reason, current in tests:
                with warnings.catch_warnings(), ZipFile(apk, "w") as archive:
                    warnings.simplefilter("ignore", UserWarning)  # intentional duplicate entry
                    for name, payload in current:
                        archive.writestr(name, payload)
                with self.subTest(kind=kind, reason=reason), \
                        patch.object(verifier.subprocess, "check_output", side_effect=[badging, manifest]), \
                        self.assertRaisesRegex(verifier.VerificationError, "native inventory|AArch64 ELF|Gradle stripped ELF|non-regular native entry"):
                    verifier.verify_apk(apk, kind, "", False, self.root, "", "aapt", stripped)

    def test_native_payloads_reject_incompatible_load_segment_geometry(self):
        apk, _, stripped = self.outputs()
        with ZipFile(apk) as archive:
            pristine = {n: archive.read(n) for n in archive.namelist()}
        label = "lib/arm64-v8a/" + HOSTS[0]
        expected = pristine[label]
        cases = (
            ("4 KiB second PT_LOAD", "<Q", 120 + 48, 4096, "16 KiB"),
            ("non-power-of-two alignment", "<Q", 120 + 48, 24576, "16 KiB"),
            ("offset/address not congruent", "<Q", 120 + 16, 0x8100, "16 KiB"),
            ("missing program table", "<H", 56, 0, "program headers"),
            ("truncated program table", "<Q", 32, len(expected) - 8, "program headers"),
            ("invalid program entry size", "<H", 54, 40, "program headers"),
            ("missing PT_LOAD", "<I", 64, 4, "PT_LOAD"),
        )
        for reason, fmt, offset, value, text in cases:
            payload = bytearray(expected)
            struct.pack_into(fmt, payload, offset, value)
            if reason == "missing PT_LOAD":
                struct.pack_into("<I", payload, 120, 4)
            with self.subTest(reason=reason):
                # Even byte-identical APK and stripped output must refuse this shape.
                self.write_native_variant(apk, stripped, pristine, label, bytes(payload))
                with ZipFile(apk) as archive, self.assertRaisesRegex(verifier.VerificationError, text):
                    verifier.native_payloads(archive, "debug", stripped)

        # Greater valid alignment is compatible when offset/VA agree with it.
        wider = bytearray(expected)
        struct.pack_into("<Q", wider, 120 + 48, 32768)
        self.write_native_variant(apk, stripped, pristine, label, bytes(wider))
        with ZipFile(apk) as archive:
            actual = verifier.native_payloads(archive, "debug", stripped)
        self.assertEqual(actual[HOSTS[0]], bytes(wider))

    @staticmethod
    def write_native_variant(apk, stripped, original, mutated_name, changed):
        with ZipFile(apk, "w") as archive:
            for name, data in original.items():
                archive.writestr(name, changed if name == mutated_name else data)
        (stripped / Path(mutated_name).name).write_bytes(changed)

    def test_absent_apk_is_not_replaced_by_an_old_build_type(self):
        self.apks["debug"].unlink()
        legacy = self.build / "outputs/apk/debug/app-debug.apk"
        legacy.parent.mkdir(parents=True)
        legacy.write_bytes(b"old output")
        with self.assertRaises(verifier.VerificationError):
            self.outputs("debug", legacy)

    def test_positive_control_checks_own_raw_and_stripped_core_not_other_variant(self):
        # Synthetic bytes/pins exercise the checks without touching real source, keys, or pins.
        raw_dir = self.root / "app/src/main/jniLibs/arm64-v8a"
        raw_dir.mkdir(parents=True)
        badging = "package: name='dev.plump.emulator' versionCode='8'\nlaunchable-activity: name='dev.plump.emulator.MainActivity'\n"
        for kind in ("debug", "release"):
            apk, classes, stripped = self.outputs(kind)
            manifest, resources, legacy, modern = backup_dumps(debug=kind == "debug")
            pins = []
            with ZipFile(apk, "w") as archive:
                for filename in HOSTS:
                    archive.writestr("lib/arm64-v8a/" + filename, (stripped / filename).read_bytes())
                for core, filename, prefix in verifier.CORES:
                    raw = ("input-" + core).encode()
                    packed = elf(kind + "-" + core)
                    (raw_dir / filename).write_bytes(raw)
                    (stripped / filename).write_bytes(packed)
                    archive.writestr("lib/arm64-v8a/" + filename, packed)
                    pins.extend((f'static final String {prefix}_UNSTRIPPED_INPUT_SHA256 = "{verifier.sha256(raw)}";',
                                 f'static final String {prefix}_{kind.upper()}_PACKAGED_SHA256 = "{verifier.sha256(packed)}";'))
            with self.subTest(kind=kind), patch.object(verifier, "REPO", self.root), \
                    patch.object(verifier.subprocess, "check_output",
                                 side_effect=[badging, manifest, resources, legacy, modern]), \
                    patch.object(verifier, "java_probe") as java:
                verifier.verify_apk(apk, kind, "\n".join(pins), True, self.root, str(classes), "aapt", stripped)
                self.assertEqual([c.args[-1] for c in java.call_args_list], ["accept", "reject", "reject", "accept"])
                self.assertTrue(all(c.args[0] == str(classes) and c.args[3] == kind for c in java.call_args_list))
            provenance = AppSourceProvenance()
            with patch.object(verifier, "REPO", self.root), \
                    patch.object(verifier.subprocess, "check_output",
                                 side_effect=[badging, manifest, resources + provenance.dump(), legacy, modern]) as aapt, \
                    patch.object(verifier, "java_probe"):
                digest = verifier.verify_apk(apk, kind, "\n".join(pins), False, self.root, str(classes), "aapt",
                                             stripped, app_source_revision=provenance.REV)
                self.assertEqual(digest, verifier.sha256(apk.read_bytes()))
                self.assertEqual([call.args[0] for call in aapt.call_args_list[-3:]], [
                    ["aapt", "dump", "--values", "resources", str(apk)],
                    ["aapt", "dump", "xmltree", str(apk), "res/Dw.xml"],
                    ["aapt", "dump", "xmltree", str(apk), "res/4j.xml"],
                ])
            with patch.object(verifier, "REPO", self.root), \
                    patch.object(verifier.subprocess, "check_output", side_effect=[badging, manifest, resources]), \
                    patch.object(verifier, "java_probe"), \
                    self.assertRaisesRegex(verifier.VerificationError, "missing, ambiguous"):
                verifier.verify_apk(apk, kind, "\n".join(pins), False, self.root, str(classes), "aapt", stripped,
                                    app_source_revision=provenance.REV)
            # AAPT can shorten a raw file path, but the compiled type cannot be hidden by a name.
            raw_table = "  resource 0x7f020000 dev.plump.emulator:raw/test_fixture: t=0x03\n"
            with ZipFile(apk, "a") as archive:
                archive.writestr("res/sZ.bin", b"fixture marker")
            with patch.object(verifier, "REPO", self.root), \
                    patch.object(verifier.subprocess, "check_output", side_effect=[badging, manifest, raw_table]), \
                    patch.object(verifier, "java_probe"), \
                    self.assertRaisesRegex(verifier.VerificationError, "compiled raw resource table"):
                verifier.verify_apk(apk, kind, "\n".join(pins), False, self.root, str(classes), "aapt", stripped)

            (stripped / "libmgba_libretro.so").write_bytes(b"not-this-variant")
            with patch.object(verifier, "REPO", self.root), \
                    patch.object(verifier.subprocess, "check_output", side_effect=[badging, manifest]), \
                    patch.object(verifier, "java_probe"):
                with self.assertRaisesRegex(verifier.VerificationError, "Gradle stripped ELF"):
                    verifier.verify_apk(apk, kind, "\n".join(pins), False, self.root, str(classes), "aapt", stripped)

    def check_backup_dump(self, kind, manifest, resources, legacy, modern):
        apk, _, stripped = self.outputs(kind)
        badging = "package: name='dev.plump.emulator'\nlaunchable-activity: name='dev.plump.emulator.MainActivity'\n"
        # This case isolates the final APK policy gate, not native/package pin verification.
        with patch.object(verifier, "CORES", ()), patch.object(verifier, "native_payloads"), \
                patch.object(verifier.subprocess, "check_output",
                             side_effect=[badging, manifest, resources, legacy, modern]):
            verifier.verify_apk(apk, kind, "", False, self.root, "", "aapt", stripped)

    def test_backup_requires_explicit_off_and_both_exact_references(self):
        for kind in ("debug", "release"):
            m, r, legacy, modern = backup_dumps(debug=kind == "debug")
            for changed in (
                    m.replace("      A: android:allowBackup(0x01010280)=(type 0x12)0x0\n", ""),
                    m.replace("allowBackup(0x01010280)=(type 0x12)0x0", "allowBackup(0x01010280)=(type 0x12)0xffffffff"),
                    m.replace("dataExtractionRules(0x0101063e)=@0x7f020001",
                              "dataExtractionRules(0x0101063e)=@0x7f020000"),
                    m + "      A: android:backupAgent(0x0101027f)=.Alternate\n",
            ):
                with self.subTest(kind=kind, manifest=changed), \
                        self.assertRaisesRegex(verifier.VerificationError, "Backup policy"):
                    self.check_backup_dump(kind, changed, r, legacy, modern)

    def test_backup_requires_unqualified_original_exclusions_in_both_formats(self):
        m, r, legacy, modern = backup_dumps(debug=False)
        for resources, old, new in (
                (r.replace("res/4j.xml", "res/Dw.xml"), legacy, modern),
                (r.replace("(default)", "es"), legacy, modern),
                (r + r[r.index("      config"):].replace("(default)", "en"), legacy, modern),
                (r.replace("res/4j.xml", "res/../4j.xml"), legacy, modern),
                (r, legacy.replace('path="."', 'path="pictures"'), modern),
                (r, legacy, modern[:modern.index("  E: device-transfer")]),
                (r, legacy, modern + "  E: include (line=9)\n"),
        ):
            with self.subTest(resources=resources, legacy=old, modern=new), \
                    self.assertRaisesRegex(verifier.VerificationError, "Backup policy"):
                self.check_backup_dump("release", m, resources, old, new)

    def test_production_rejects_runtime_permissions_and_instrumentation(self):
        apk, _, stripped = self.outputs()
        badging = "package: name='dev.plump.emulator'\nlaunchable-activity: name='dev.plump.emulator.MainActivity'\n"
        attributes = ("A: android:extractNativeLibs(0x010104ea)=(type 0x12)0xffffffff\n"
                      "A: android:debuggable(0x0101000f)=(type 0x12)0xffffffff")
        for element in ("uses-permission", "uses-permission-sdk-23", "instrumentation"):
            with self.subTest(element=element), \
                    patch.object(verifier.subprocess, "check_output", side_effect=[
                        badging, f"  E: manifest (line=1)\n    E: {element} (line=2)\n" + attributes]), \
                    self.assertRaisesRegex(verifier.VerificationError, "offline production manifest"):
                verifier.verify_apk(apk, "debug", "", False, self.root, "", "aapt", stripped)

    def test_production_rejects_packaged_asset_and_raw_payloads(self):
        apk, _, stripped = self.outputs()
        badging = "package: name='dev.plump.emulator'\nlaunchable-activity: name='dev.plump.emulator.MainActivity'\n"
        manifest = ("A: android:extractNativeLibs(0x010104ea)=(type 0x12)0xffffffff\n"
                    "A: android:debuggable(0x0101000f)=(type 0x12)0xffffffff")
        with ZipFile(apk, "r") as archive:
            native = [(name, archive.read(name)) for name in archive.namelist()]
        for filename in ("assets/private/fixture", "res/raw/test_fixture.bin", "res/raw-en/test_fixture.bin"):
            with self.subTest(filename=filename):
                with ZipFile(apk, "w") as archive:
                    for name, data in native:
                        archive.writestr(name, data)
                    archive.writestr(filename, b"fixture marker")
                with patch.object(verifier.subprocess, "check_output", side_effect=[badging, manifest]), \
                        self.assertRaisesRegex(verifier.VerificationError, "production payload"):
                    verifier.verify_apk(apk, "debug", "", False, self.root, "", "aapt", stripped)

    def test_renamed_fixture_archive_rejected_by_compiled_manifest(self):
        apk, _, stripped = self.outputs()
        for package, launcher in (("dev.plump.emulator.e3test", "dev.plump.emulator.E3TestActivity"),
                                  ("dev.plump.emulator", "dev.plump.emulator.E3TestActivity")):
            badging = f"package: name='{package}' versionCode='8'\nlaunchable-activity: name='{launcher}'\n"
            with self.subTest(package=package), patch.object(verifier.subprocess, "check_output", return_value=badging):
                with self.assertRaisesRegex(verifier.VerificationError, "production application"):
                    verifier.verify_apk(apk, "debug", "", False, self.root, "", "aapt", stripped)

    def test_packaged_bytes_must_still_match_the_production_pin(self):
        apk, _, stripped = self.outputs()
        badging = "package: name='dev.plump.emulator' versionCode='8'\nlaunchable-activity: name='dev.plump.emulator.MainActivity'\n"
        manifest = "A: android:debuggable(0x0101000f)=(type 0x12)0xffffffff\nA: android:extractNativeLibs(0x010104ea)=(type 0x12)0xffffffff"
        source = 'static final String MGBA_DEBUG_PACKAGED_SHA256 = "' + "a" * 64 + '";'
        with patch.object(verifier.subprocess, "check_output", side_effect=[badging, manifest]):
            with self.assertRaisesRegex(verifier.VerificationError, "SHA-256 mismatch"):
                verifier.verify_apk(apk, "debug", source, False, self.root, "", "aapt", stripped)


if __name__ == "__main__":
    unittest.main()
