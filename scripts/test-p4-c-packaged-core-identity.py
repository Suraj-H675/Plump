#!/usr/bin/env python3
"""Verify production APK inputs, native runtime pins and offline package limits.

Run after :app:assembleProductionDebug and :app:assembleProductionRelease.
Never installs an APK or reads phone data.
"""

import argparse
import hashlib
import json
import os
import re
import stat
import struct
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path


REPO = Path(__file__).resolve().parent.parent
JAVA = REPO / "app/src/main/java/dev/plump/emulator/PinnedCheckpointIdentity.java"
CORES = (
    ("mgba", "libmgba_libretro.so", "MGBA"),
    ("melonds", "libmelondsds_libretro.so", "MELONDS"),
)


NATIVE_FILES = tuple(core[1] for core in CORES) + ("libplump_host.so", "libplump_ds_host.so")


class VerificationError(Exception):
    pass


def sha256(payload):
    return hashlib.sha256(payload).hexdigest()


def pin(source, name):
    matches = re.findall(
        rf'^\s*static final String {re.escape(name)} = "([0-9a-f]{{64}})";',
        source,
        re.MULTILINE,
    )
    if len(matches) != 1:
        raise VerificationError(f"Exactly one literal production pin required: {name}")
    return matches[0]


def require_digest(label, payload, expected):
    actual = sha256(payload)
    if actual != expected:
        raise VerificationError(f"{label}: SHA-256 mismatch (expected {expected}, actual {actual})")
    print(f"PASS {label}: {len(payload)} bytes SHA-256 {actual}")
    return actual


def java_probe(classpath, file, core_id, variant, expectation):
    subprocess.run(
        ["java", "-cp", classpath, "dev.plump.emulator.PackagedCheckpointIdentityProbe",
         str(file), core_id, variant, expectation],
        check=True,
    )


def regular_file(path):
    # This verifier runs after a trusted, finished build. Reject cross-build symlink
    # aliases (including parent directories); this does not attest who wrote the file.
    try:
        if path.resolve(strict=True) == path.absolute() and path.is_file():
            return path
    except (OSError, RuntimeError):
        pass
    raise VerificationError(f"Missing, non-regular or symlinked input: {path}")


def unique_fields(pairs):
    fields = {}
    for key, value in pairs:
        if key in fields:
            raise VerificationError(f"Ambiguous Gradle metadata: duplicate field {key}")
        fields[key] = value
    return fields


def production_outputs(build, variant, requested_apk=None):
    """Bind APK, Java classes and stripped ELFs to one real production build type."""
    if variant not in ("debug", "release"):
        raise VerificationError(f"Unknown production build type: {variant}")
    name = "production" + variant.capitalize()
    role = "Production" + variant.capitalize()
    output = build / "outputs/apk/production" / variant
    manifest = regular_file(output / "output-metadata.json")
    try:
        meta = json.loads(manifest.read_text(encoding="utf-8"), object_pairs_hook=unique_fields)
        if (meta["version"] != 3 or meta["artifactType"] != {"type": "APK", "kind": "Directory"}
                or meta["applicationId"] != "dev.plump.emulator" or meta["variantName"] != name):
            raise VerificationError(f"{name}: not the expected Gradle production APK metadata")
        elements = meta["elements"]
        if (not isinstance(elements, list) or len(elements) != 1
                or elements[0]["type"] != "SINGLE" or elements[0]["filters"] != []):
            raise VerificationError(f"{name}: expected a single, unfiltered APK")
        filename = elements[0]["outputFile"]
        if not isinstance(filename, str) or Path(filename).name != filename or not filename.endswith(".apk"):
            raise VerificationError(f"{name}: invalid Gradle output filename")
    except (KeyError, IndexError, TypeError, ValueError) as error:
        raise VerificationError(f"{name}: malformed Gradle APK metadata") from error

    apk = regular_file(output / filename)
    if {p for p in output.iterdir() if p.suffix.lower() == ".apk"} != {apk}:
        raise VerificationError(f"{name}: missing or ambiguous assembled APK in {output}")
    # Keep explicit archived paths useful, but never let a filename override provenance.
    if requested_apk is not None and (not requested_apk.is_file() or
            (not apk.samefile(requested_apk) and apk.read_bytes() != requested_apk.read_bytes())):
        raise VerificationError(f"{name}: requested APK is not the recorded production output")
    intermediates = build / "intermediates"
    classes = intermediates / "javac" / name / f"compile{role}JavaWithJavac/classes"
    stripped = intermediates / "stripped_native_libs" / name / f"strip{role}DebugSymbols/out/lib/arm64-v8a"
    regular_file(classes / "dev/plump/emulator/PinnedCheckpointIdentity.class")
    for filename in NATIVE_FILES:
        regular_file(stripped / filename)
    if ({p.name for p in stripped.parent.iterdir()} != {"arm64-v8a"}
            or {p.name for p in stripped.iterdir()} != set(NATIVE_FILES)):
        raise VerificationError(f"{name}: unexpected stripped native inventory")
    return apk, classes, stripped


def require_16k_load_alignment(label, data):
    """Check PT_LOAD alignment for ELF64 bytes already identified as AArch64."""
    page_size = 16 * 1024
    program_header = struct.Struct("<IIQQQQQQ")
    start, = struct.unpack_from("<Q", data, 32)  # e_phoff
    entry_size, count = struct.unpack_from("<HH", data, 54)  # e_phentsize, e_phnum
    if (start < 64 or entry_size != program_header.size or count in (0, 0xffff)
            or start + entry_size * count > len(data)):
        raise VerificationError(f"{label}: invalid or unavailable ELF program headers")

    loadable = False
    for index in range(count):
        kind, _, offset, address, _, _, _, alignment = program_header.unpack_from(
            data, start + index * entry_size)
        if kind != 1:  # PT_LOAD
            continue
        loadable = True
        if (alignment < page_size or (alignment & (alignment - 1))
                or (address - offset) % alignment):
            raise VerificationError(f"{label}: PT_LOAD {index} is not aligned for 16 KiB Android pages")
    if not loadable:
        raise VerificationError(f"{label}: ELF has no PT_LOAD segment")


def native_payloads(archive, variant, stripped_dir):
    names = archive.namelist()
    expected = {"lib/arm64-v8a/" + filename for filename in NATIVE_FILES}
    native = {name for name in names if name.startswith("lib/") or name.lower().endswith(".so")}
    if len(names) != len(set(names)) or native != expected:
        raise VerificationError(f"{variant}: wrong native inventory or duplicate APK entry")
    payloads = {}
    for filename in NATIVE_FILES:
        entry = archive.getinfo("lib/arm64-v8a/" + filename)
        # ZIP creators may omit Unix type bits. If present, a native entry must be regular.
        if entry.create_system == 3 and stat.S_IFMT(entry.external_attr >> 16) not in (0, stat.S_IFREG):
            raise VerificationError(f"{variant}: non-regular native entry: {filename}")
        data = archive.read(entry)
        if (len(data) < 64 or data[:7] != b"\x7fELF\x02\x01\x01"
                or struct.unpack_from("<HHI", data, 16) != (3, 183, 1)):
            raise VerificationError(f"{variant}: {filename} is not an AArch64 ELF shared object")
        require_16k_load_alignment(f"{variant}: {filename}", data)
        if regular_file(stripped_dir / filename).read_bytes() != data:
            raise VerificationError(f"{variant}: Gradle stripped ELF differs from APK: {filename}")
        payloads[filename] = data
    return payloads


def verify_apk(apk, variant, source, negative_test, scratch, classpath, aapt, stripped_dir):
    if not apk.is_file():
        raise VerificationError(f"{variant}: assembled APK is missing: {apk}")
    print(f"APK {variant}: {apk.relative_to(REPO) if apk.is_relative_to(REPO) else apk}"
          f" SHA-256 {sha256(apk.read_bytes())}")
    badging = subprocess.check_output([str(aapt), "dump", "badging", str(apk)], text=True)
    if (re.findall(r"^package: name='([^']+)'", badging, re.MULTILINE) != ["dev.plump.emulator"]
            or re.findall(r"^launchable-activity: name='([^']+)'", badging, re.MULTILINE)
            != ["dev.plump.emulator.MainActivity"]):
        raise VerificationError(f"{variant}: APK does not declare the production application and launcher")
    manifest = subprocess.check_output([str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"],
                                       text=True)
    if re.search(r"^[ \t]*E:[ \t]+(?:uses-permission[\w-]*|instrumentation)\b", manifest, re.MULTILINE):
        raise VerificationError(f"{variant}: offline production manifest requests permissions or instrumentation")
    debuggable = bool(re.search(r'android:debuggable\(.*0xffffffff', manifest))
    extracts_libs = bool(re.search(r'android:extractNativeLibs\(.*0xffffffff', manifest))
    if debuggable != (variant == "debug"):
        raise VerificationError(f"{variant}: APK manifest debuggable flag disagrees with runtime pin selection")
    if not extracts_libs:
        raise VerificationError(f"{variant}: APK does not promise extracted nativeLibraryDir files")
    print(f"PASS {variant} manifest: debuggable={debuggable}, extractNativeLibs=true")

    with zipfile.ZipFile(apk) as archive:
        payloads = native_payloads(archive, variant, stripped_dir)
        if any(name.startswith("assets/") or re.match(r"^res/raw(?:-[^/]+)?/", name)
               for name in archive.namelist()):
            raise VerificationError(f"{variant}: unexpected production payload in assets or raw resources")
        for core, filename, key in CORES:
            packed = payloads[filename]
            runtime = pin(source, f"{key}_{variant.upper()}_PACKAGED_SHA256")
            require_digest(f"{variant} APK installed-extraction bytes {core}", packed, runtime)
            installed_copy = scratch / f"{variant}-{filename}"
            installed_copy.write_bytes(packed)
            java_probe(classpath, installed_copy,
                       "mgba-libretro" if core == "mgba" else "melonds-libretro-ds",
                       variant, "accept")
            source_file = regular_file(REPO / "app/src/main/jniLibs/arm64-v8a" / filename)
            unstripped = pin(source, f"{key}_UNSTRIPPED_INPUT_SHA256")
            require_digest(f"unstripped source/build input {core}", source_file.read_bytes(), unstripped)
            if core == "mgba":
                # The exact original defect: the source ELF must NOT pass the packaged runtime pin.
                java_probe(classpath, source_file, "mgba-libretro", variant, "reject")

            if negative_test and core == "mgba":
                modified = bytearray(packed)
                modified[len(modified) // 2] ^= 1
                changed_copy = scratch / f"altered-{variant}-{filename}"
                changed_copy.write_bytes(modified)
                try:
                    require_digest("deliberately altered mGBA APK ELF", modified, runtime)
                except VerificationError:
                    print(f"PASS {variant} NEGATIVE: unexpected packaged mGBA digest rejected")
                else:
                    raise VerificationError("An altered packaged mGBA binary was incorrectly accepted")
                java_probe(classpath, changed_copy, "mgba-libretro", variant, "reject")

    # The ZIP entry paths may have been shortened by the resource optimizer.
    resources = subprocess.check_output([str(aapt), "dump", "resources", str(apk)], text=True)
    if re.search(r"\bresource\s+0x[0-9a-fA-F]+\s+[^\s:]+:raw/", resources):
        raise VerificationError(f"{variant}: unexpected production payload in the compiled raw resource table")
    print(f"PASS {variant} offline manifest and payload limits")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--debug-apk", type=Path,
                        help="Optional byte-identical copy of the recorded productionDebug output")
    parser.add_argument("--release-apk", type=Path,
                        help="Optional byte-identical copy of the recorded productionRelease output")
    parser.add_argument("--negative-test", action="store_true",
                        help="Check that one altered packaged mGBA byte is rejected per variant")
    args = parser.parse_args()
    try:
        source = JAVA.read_text(encoding="utf-8")
        work = REPO / "app/build/p4-c-identity-review"
        work.mkdir(parents=True, exist_ok=True)
        android_sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
                           or Path.home() / "Android/Sdk")
        android_jar = android_sdk / "platforms/android-35/android.jar"
        aapt = android_sdk / "build-tools/35.0.0/aapt"
        if not android_jar.is_file() or not aapt.is_file():
            raise VerificationError("Configure Android SDK 35 before verifying runtime Java")
        with tempfile.TemporaryDirectory(prefix="apk-identity-", dir=work) as scratch_name:
            scratch = Path(scratch_name)
            for variant, requested in (("debug", args.debug_apk), ("release", args.release_apk)):
                apk, app_classes, stripped = production_outputs(REPO / "app/build", variant, requested)
                probe_classes = scratch / (variant + "-classes")
                probe_classes.mkdir()
                classpath = os.pathsep.join((str(probe_classes), str(app_classes), str(android_jar)))
                subprocess.run(["javac", "--release", "17", "-cp", classpath, "-d", str(probe_classes),
                                str(REPO / "tests/identity/PackagedCheckpointIdentityProbe.java")], check=True)
                verify_apk(apk, variant, source, args.negative_test, scratch, classpath, aapt, stripped)
    except (OSError, subprocess.CalledProcessError, zipfile.BadZipFile, VerificationError) as error:
        print(f"FAIL packaged checkpoint identity: {error}", file=sys.stderr)
        return 1
    print("PASS both assembled APK variants contain exactly pinned runtime core binaries")
    return 0


if __name__ == "__main__":
    sys.exit(main())
