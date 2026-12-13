"""Production output selection tests. Host-only: no SDK, signing keys, or game data."""
import importlib.util
import json
import stat
import struct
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
            manifest = "A: android:extractNativeLibs(0x010104ea)=(type 0x12)0xffffffff"
            if kind == "debug":
                manifest += "\nA: android:debuggable(0x0101000f)=(type 0x12)0xffffffff"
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
            resources = "  resource 0x7f010000 dev.plump.emulator:xml/backup_exclusions: t=0x03\n"
            with self.subTest(kind=kind), patch.object(verifier, "REPO", self.root), \
                    patch.object(verifier.subprocess, "check_output", side_effect=[badging, manifest, resources]), \
                    patch.object(verifier, "java_probe") as java:
                verifier.verify_apk(apk, kind, "\n".join(pins), True, self.root, str(classes), "aapt", stripped)
                self.assertEqual([c.args[-1] for c in java.call_args_list], ["accept", "reject", "reject", "accept"])
                self.assertTrue(all(c.args[0] == str(classes) and c.args[3] == kind for c in java.call_args_list))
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
