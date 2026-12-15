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


def require_app_source(expected, *, assembled):
    """Verify the hosted checkout before any build and again before a receipt."""
    if not re.fullmatch(r"[0-9a-f]{40}", expected) or expected == "0" * 40:
        raise VerificationError("App source revision must be an exact nonzero Git SHA-1")

    def git(*args):
        return subprocess.check_output(["git", "--no-replace-objects", "-C", str(REPO), *args])

    if (Path(os.fsdecode(git("rev-parse", "--show-toplevel").rstrip(b"\n"))) != REPO
            or git("rev-parse", "--verify", "HEAD^{commit}").strip() != expected.encode("ascii")):
        raise VerificationError("App source checkout does not match the expected commit")
    if (git("status", "--porcelain=v1", "--untracked-files=no", "-z")
            or any(not entry.startswith(b"H ") for entry in git("ls-files", "-v", "-z").split(b"\0") if entry)):
        raise VerificationError("App source checkout has tracked changes or hidden index entries")

    # Compare raw build inputs to Git's tree, independent of status stat caches,
    # local filters or assume-clean flags. Only the documented Windows launcher
    # has a checkout line-ending conversion.
    tree = git("rev-parse", "HEAD^{tree}").strip().decode("ascii")
    for entry in git("ls-tree", "-rz", "--full-tree", tree).split(b"\0")[:-1]:
        metadata, name = entry.split(b"\t", 1)
        mode, kind, digest = metadata.split()
        if kind != b"blob" or mode not in (b"100644", b"100755"):
            raise VerificationError("App source tree contains an unsupported Git entry")
        checked = regular_file(REPO / os.fsdecode(name))
        source = checked.read_bytes()
        if name == b"gradlew.bat":
            source = source.replace(b"\r\n", b"\n")
        blob = hashlib.sha1(b"blob " + str(len(source)).encode("ascii") + b"\0" + source).hexdigest()
        if blob.encode("ascii") != digest or bool(checked.stat().st_mode & stat.S_IXUSR) != (mode == b"100755"):
            raise VerificationError(f"App source input differs from the Git tree: {os.fsdecode(name)}")

    outputs = set(git("ls-files", "--others", "--directory", "--no-empty-directory", "-z").split(b"\0")) - {b""}
    if assembled:
        allowed = {b".gradle/", b".kotlin/", b"app/.cxx/", b"app/build/", b"app/src/main/jniLibs/"}
        if outputs <= allowed:
            native = REPO / "app/src/main/jniLibs"
            if {path.name for path in native.iterdir()} != {"arm64-v8a"}:
                raise VerificationError("Unexpected generated native input directory")
            abi = native / "arm64-v8a"
            if {path.name for path in abi.iterdir()} != {core[1] for core in CORES}:
                raise VerificationError("Unexpected generated native inputs")
            for _, filename, _ in CORES:
                regular_file(abi / filename)
            return tree
    elif not outputs:
        return tree
    raise VerificationError("App source checkout has unexpected untracked or ignored inputs")


def require_packaged_app_source(resources, expected):
    """Read aapt --values output: one default, literal, fully qualified string."""
    name = re.escape("dev.plump.emulator:string/plump_app_source_revision")
    spec = re.compile(rf" +spec resource (0x[0-9a-f]{{8}}) {name}: flags=0x[0-9a-f]{{8}}")
    row = re.compile(rf" +resource (0x[0-9a-f]{{8}}) {name}: (.+)")
    literal = re.compile(r' +\(string(?:8|16)\) "git-([0-9a-f]{40})"')
    lines = resources.splitlines()
    specs, values = [], []
    default = False
    for i, line in enumerate(lines):
        if line.lstrip().startswith(("type ", "Package ")):
            default = False
        if line.lstrip().startswith("config "):
            default = bool(re.fullmatch(r" +config \(default\)(?: flags=0x[0-9a-f]+(?: \[sparse\])?)?:", line))
        if match := spec.fullmatch(line):
            specs.append(match[1])
        if match := row.fullmatch(line):
            value = literal.fullmatch(lines[i + 1]) if i + 1 < len(lines) else None
            if not default or not match[2].startswith("t=0x03 ") or value is None:
                raise VerificationError("Packaged app source is not a default literal string")
            values.append((match[1], value[1]))
    if len(specs) != 1 or values != [(specs[0], expected)]:
        raise VerificationError("Packaged app source is missing, ambiguous or does not match the checkout")


def app_source_receipt(expected, tree, outputs):
    """Emit nothing until the two previously checked production outputs still match."""
    if list(outputs) != ["debug", "release"]:
        raise VerificationError("App source receipt requires both production variants")
    for variant, (apk, digest) in outputs.items():
        if sha256(regular_file(apk).read_bytes()) != digest:
            raise VerificationError(f"{variant}: APK changed before app source receipt")
    return {
        "kind": "plump-production-app-source-v1",
        "appSourceRevision": expected,
        "gitTree": tree,
        "apkSha256": {"production" + kind.capitalize(): digest for kind, (_, digest) in outputs.items()},
    }


def require_16k_load_alignment(label, data):
    """Check PT_LOAD extents and alignment for ELF64 bytes identified as AArch64."""
    page_size = 16 * 1024
    program_header = struct.Struct("<IIQQQQQQ")
    start, = struct.unpack_from("<Q", data, 32)  # e_phoff
    entry_size, count = struct.unpack_from("<HH", data, 54)  # e_phentsize, e_phnum
    if (start < 64 or entry_size != program_header.size or count in (0, 0xffff)
            or start + entry_size * count > len(data)):
        raise VerificationError(f"{label}: invalid or unavailable ELF program headers")

    loadable = False
    for index in range(count):
        kind, _, offset, address, _, file_size, memory_size, alignment = program_header.unpack_from(
            data, start + index * entry_size)
        if kind != 1:  # PT_LOAD
            continue
        loadable = True
        if file_size > memory_size:
            raise VerificationError(f"{label}: PT_LOAD {index} file size exceeds memory size")
        if file_size and offset + file_size > len(data):
            raise VerificationError(f"{label}: PT_LOAD {index} exceeds ELF file bounds")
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



def require_packaged_backup_rules(apk, aapt, manifest, resources):
    """Bind the compiled manifest's backup controls to exact packaged policy XML."""
    manifest_lines = manifest.splitlines()
    applications = [i for i, line in enumerate(manifest_lines)
                    if re.fullmatch(r"    E: application \(line=\d+\)", line)]
    if len(applications) != 1:
        raise VerificationError("Backup policy requires one compiled application element")
    attributes = {}
    for line in manifest_lines[applications[0] + 1:]:
        if not line.startswith("      A: "):
            break
        match = re.fullmatch(r"      A: android:(\w+)\(0x[0-9a-f]{8}\)=(.+)", line)
        if match:
            if match[1] in attributes:
                raise VerificationError("Duplicate compiled application attribute")
            attributes[match[1]] = match[2]
    if attributes.get("allowBackup") != "(type 0x12)0x0" or "backupAgent" in attributes:
        raise VerificationError("Backup policy requires explicit allowBackup=false and no backup agent")

    exclude = ('E: exclude', '  A: domain="root" (Raw: "root")', '  A: path="." (Raw: ".")')
    policies = (
        ("fullBackupContent", "backup_exclusions",
         ("E: full-backup-content", *("  " + line for line in exclude))),
        ("dataExtractionRules", "data_extraction_rules",
         ("E: data-extraction-rules", "  E: cloud-backup",
          *("    " + line for line in exclude), "  E: device-transfer",
          *("    " + line for line in exclude))),
    )
    used_paths = set()
    resource_lines = resources.splitlines()
    for attr, entry, expected in policies:
        link = re.fullmatch(r"@(0x[0-9a-f]{8})", attributes.get(attr, ""))
        if link is None:
            raise VerificationError(f"Backup policy requires compiled {attr} reference")
        resource = f"dev.plump.emulator:xml/{entry}"
        specs, paths = [], []
        default = False
        for i, line in enumerate(resource_lines):
            if line.lstrip().startswith(("type ", "Package ")):
                default = False
            if line.lstrip().startswith("config "):
                default = bool(re.fullmatch(r" +config \(default\)(?: flags=0x[0-9a-f]+(?: \[sparse\])?)?:", line))
            if spec := re.fullmatch(r" +spec resource (0x[0-9a-f]{8}) ([^ ]+): flags=0x[0-9a-f]{8}", line):
                if spec[1] == link[1] or spec[2] == resource:
                    specs.append((spec[1], spec[2]))
            if row := re.fullmatch(r" +resource (0x[0-9a-f]{8}) ([^ ]+): (.+)", line):
                if row[1] != link[1] and row[2] != resource:
                    continue
                literal = (re.fullmatch(r' +\(string(?:8|16)\) "(res/(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-][A-Za-z0-9_.-]*\.xml)"',
                                         resource_lines[i + 1]) if i + 1 < len(resource_lines) else None)
                if not default or (row[1], row[2]) != (link[1], resource) or not row[3].startswith("t=0x03 ") or not literal:
                    raise VerificationError(f"Backup policy has invalid or qualified {resource}")
                paths.append(literal[1])
        if specs != [(link[1], resource)] or len(paths) != 1 or paths[0] in used_paths:
            raise VerificationError(f"Backup policy has missing, ambiguous or aliased {resource}")
        used_paths.add(paths[0])
        xml = subprocess.check_output([str(aapt), "dump", "xmltree", str(apk), paths[0]], text=True)
        normalized = tuple(re.sub(r" \((?:line)=\d+\)$", "", line) if line.lstrip().startswith("E: ") else line
                           for line in xml.splitlines())
        if normalized != expected:
            raise VerificationError(f"Backup policy XML differs from the expected {entry} exclusions")

def verify_apk(apk, variant, source, negative_test, scratch, classpath, aapt, stripped_dir,
               app_source_revision=None):
    if not apk.is_file():
        raise VerificationError(f"{variant}: assembled APK is missing: {apk}")
    digest = sha256(apk.read_bytes())
    print(f"APK {variant}: {apk.relative_to(REPO) if apk.is_relative_to(REPO) else apk}"
          f" SHA-256 {digest}")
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
    resources = subprocess.check_output(
        [str(aapt), "dump", "--values", "resources", str(apk)], text=True)
    if re.search(r"\bresource\s+0x[0-9a-fA-F]+\s+[^\s:]+:raw/", resources):
        raise VerificationError(f"{variant}: unexpected production payload in the compiled raw resource table")
    if app_source_revision is not None:
        require_packaged_app_source(resources, app_source_revision)
    require_packaged_backup_rules(apk, aapt, manifest, resources)
    print(f"PASS {variant} offline manifest, backup exclusions and payload limits")
    return digest



def verify_save_library_reopen(app_classes, android_jar, scratch):
    """Exercise the built Java save stores in separate, bounded host JVMs."""
    work = scratch.absolute() / "save-library-reopen"
    classes = work / "classes"
    fixture = work / "synthetic-app"
    classes.mkdir(parents=True)
    fixture.mkdir()
    built = os.pathsep.join(str(path.absolute()) for path in (app_classes, android_jar))
    runtime = os.pathsep.join((str(classes), built))

    def run(*args):
        try:
            subprocess.run(args, cwd=work, check=True, timeout=15)
        except subprocess.TimeoutExpired as error:
            raise VerificationError("Synthetic save-library host check timed out") from error

    def inventory():
        result = {}
        for path in fixture.rglob("*"):
            name = path.relative_to(fixture)
            if path.is_symlink() or not (path.is_dir() or path.is_file()):
                raise VerificationError("Unexpected entry in synthetic save-library fixture")
            result[name] = None if path.is_dir() else sha256(path.read_bytes())
        return result

    run("javac", "--release", "17", "-proc:none", "-implicit:none", "-cp", built, "-d", str(classes),
        str(REPO / "tests/identity/SaveLibraryJournalProbe.java"))
    probe = ("java", "-cp", runtime, "dev.plump.emulator.SaveLibraryJournalProbe")
    run(*probe, "write", str(fixture))
    before = inventory()
    for phase in ("same", "changed", "same"):
        run(*probe, phase, str(fixture))
        if inventory() != before:
            raise VerificationError(f"Synthetic save-library inventory changed after {phase}")
    print("PASS separate host JVMs reopened unchanged DS/GBA saves; changed pins refused")

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--debug-apk", type=Path,
                        help="Optional byte-identical copy of the recorded productionDebug output")
    parser.add_argument("--release-apk", type=Path,
                        help="Optional byte-identical copy of the recorded productionRelease output")
    parser.add_argument("--negative-test", action="store_true",
                        help="Check that one altered packaged mGBA byte is rejected per variant")
    parser.add_argument("--check-save-library-reopen", action="store_true",
                        help="Check synthetic save-library reopening in the built release Java classes")
    provenance = parser.add_mutually_exclusive_group()
    provenance.add_argument("--preflight-app-source", metavar="SHA",
                            help="Only verify the checkout is fresh and at the expected commit")
    provenance.add_argument("--verify-app-source", metavar="SHA",
                            help="Require the expected checkout and exact scalar in both production APKs")
    args = parser.parse_args()
    if args.preflight_app_source is not None and args.check_save_library_reopen:
        parser.error("--check-save-library-reopen requires assembled production outputs")
    try:
        if args.preflight_app_source is not None:
            require_app_source(args.preflight_app_source, assembled=False)
            return 0
        revision = args.verify_app_source
        if revision is not None:
            require_app_source(revision, assembled=True)
        source = JAVA.read_text(encoding="utf-8")
        work = REPO / "app/build/p4-c-identity-review"
        work.mkdir(parents=True, exist_ok=True)
        android_sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
                           or Path.home() / "Android/Sdk")
        android_jar = android_sdk / "platforms/android-35/android.jar"
        aapt = android_sdk / "build-tools/35.0.0/aapt"
        if not android_jar.is_file() or not aapt.is_file():
            raise VerificationError("Configure Android SDK 35 before verifying runtime Java")
        outputs = {}
        with tempfile.TemporaryDirectory(prefix="apk-identity-", dir=work) as scratch_name:
            scratch = Path(scratch_name)
            for variant, requested in (("debug", args.debug_apk), ("release", args.release_apk)):
                apk, app_classes, stripped = production_outputs(REPO / "app/build", variant, requested)
                probe_classes = scratch / (variant + "-classes")
                probe_classes.mkdir()
                classpath = os.pathsep.join((str(probe_classes), str(app_classes), str(android_jar)))
                subprocess.run(["javac", "--release", "17", "-cp", classpath, "-d", str(probe_classes),
                                str(REPO / "tests/identity/PackagedCheckpointIdentityProbe.java")], check=True)
                digest = verify_apk(apk, variant, source, args.negative_test, scratch, classpath, aapt, stripped,
                                    app_source_revision=revision)
                outputs[variant] = (apk, digest)
                if args.check_save_library_reopen and variant == "release":
                    verify_save_library_reopen(app_classes, android_jar, scratch)
        if revision is not None:
            tree = require_app_source(revision, assembled=True)
            print("APP_SOURCE_RECEIPT " + json.dumps(app_source_receipt(revision, tree, outputs), sort_keys=True))
    except (OSError, subprocess.CalledProcessError, zipfile.BadZipFile, VerificationError) as error:
        print(f"FAIL packaged checkpoint identity: {error}", file=sys.stderr)
        return 1
    print("PASS both assembled APK variants contain exactly pinned runtime core binaries")
    return 0


if __name__ == "__main__":
    sys.exit(main())
