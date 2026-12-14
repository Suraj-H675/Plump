"""Offline bootstrap regressions; all Git data and all script output are disposable."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parents[2] / "scripts"
HELPER = SCRIPTS / "pinned-source.sh"
ENTRIES = ("build-mgba-arm64.sh", "build-melonds-ds-arm64.sh")


class PinnedSourcesTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="plump source test ")
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.home = self.root / "home"
        self.home.mkdir()
        self.env = dict(PATH=os.environ["PATH"], HOME=str(self.home),
                        XDG_CACHE_HOME=str(self.home / "cache"),
                        GIT_CONFIG_NOSYSTEM="1", GIT_ALLOW_PROTOCOL="file",
                        GIT_TERMINAL_PROMPT="0", LC_ALL="C")
        self.up = self.root / "fixture"
        self.cmd("git", "init", "-q", self.up)
        self.git("config", "user.name", "Test")
        self.git("config", "user.email", "test@example.invalid")
        (self.up / "src").mkdir()
        (self.up / "src/core").write_text("release")
        self.git("add", ".")
        self.git("commit", "-qm", "fixture pin")
        self.pin = self.git("rev-parse", "HEAD").stdout.strip()
        (self.up / "src/core").write_text("new default tip")
        self.git("commit", "-qam", "not the pin")
        self.cache = self.root / "cache with spaces" / "core"
        self.scripts = self.root / "project/scripts"
        self.scripts.mkdir(parents=True)
        for name in (HELPER.name, *ENTRIES):
            shutil.copy(SCRIPTS / name, self.scripts)
        self.ndk = self.root / "ndk"
        (self.ndk / "build/cmake").mkdir(parents=True)
        (self.ndk / "build/cmake/android.toolchain.cmake").touch()
        (self.ndk / "source.properties").write_bytes(b"Pkg.Revision = 28.2.13676358\r\n")
        self.env["ANDROID_NDK_ROOT"] = str(self.ndk)
        sdk = self.root / "sdk"
        sdk_tools = sdk / "cmake/3.22.1/bin"
        sdk_tools.mkdir(parents=True)
        for name in ("cmake", "ninja"):
            binary = sdk_tools / name
            binary.write_text("#!/bin/sh\nexit 70\n")  # no native build in these tests
            binary.chmod(0o755)
        self.env["ANDROID_SDK_ROOT"] = str(sdk)

    def cmd(self, *args, check=True, env=None):
        return subprocess.run(args, env=self.env if env is None else env, cwd=self.root,
                              text=True, capture_output=True, timeout=15, check=check)

    def git(self, *args):
        return self.cmd("git", "-C", self.up, *args)

    def helper(self, fn, *args, check=True):
        return self.cmd("bash", "-euc", 'source "$1"; shift; "$@"', "test", HELPER,
                        fn, *args, check=check)

    def prepare(self, *, check=True):
        return self.helper("plump_prepare_checkout", "core", self.cache, self.pin,
                           self.up.as_uri(), "src", check=check)

    def test_new_and_existing_cache_pin_non_default_commit(self):
        self.prepare()
        self.assertEqual((self.cache / "src/core").read_text(), "release")
        self.assertEqual(self.cmd("git", "-C", self.cache, "rev-parse", "HEAD").stdout.strip(), self.pin)
        self.up.rename(self.root / "no-longer-available")
        self.prepare()  # must reuse exact clean checkout offline
        (self.cache / "src/core").write_text("owner change")
        r = self.prepare(check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("dirty checkout", r.stderr)
        self.assertEqual((self.cache / "src/core").read_text(), "owner change")

    def test_existing_wrong_checkout_and_stale_export_are_preserved(self):
        head = self.git("rev-parse", "HEAD").stdout
        r = self.helper("plump_verify_checkout", "core", self.up, self.pin, check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("wrong revision", r.stderr)
        self.assertEqual(self.git("rev-parse", "HEAD").stdout, head)
        self.prepare()
        tree = self.root / "export"
        for _ in range(2):
            self.helper("plump_export_checkout", "core", self.cache, self.pin, tree)
        (tree / "src/core").write_text("stale")
        r = self.helper("plump_export_checkout", "core", self.cache, self.pin, tree, check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("differs from pinned Git export", r.stderr)
        self.assertEqual((tree / "src/core").read_text(), "stale")

    def test_mgba_build_metadata_is_independent_of_warm_donor(self):
        # The donor is on a branch, two commits deep, with a release tag and
        # non-default abbreviation. None may change version.c in the build.
        sha = self.git("rev-parse", "HEAD").stdout.strip()
        self.git("tag", "-a", "-m", "fixture", "fixture-release")
        self.git("config", "core.abbrev", "12")
        self.cmd("git", "config", "--global", "core.abbrev", "10")
        self.helper("plump_prepare_mgba_build_source", self.up, self.cache, sha)
        self.assertEqual(self.cmd("git", "-C", self.cache, "describe", "--always").stdout.strip(), sha[:7])
        self.assertEqual(self.cmd("git", "-C", self.cache, "rev-list", "--count", "HEAD").stdout.strip(), "1")
        self.assertEqual(self.git("describe", "--exact-match").stdout.strip(), "fixture-release")
        self.assertEqual(self.git("rev-list", "--count", "HEAD").stdout.strip(), "2")
        self.cmd("git", "-C", self.cache, "tag", "unexpected")
        r = self.helper("plump_prepare_mgba_build_source", self.up, self.cache, sha, check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("generated source metadata differs", r.stderr)
        self.assertIn("unexpected", self.cmd("git", "-C", self.cache, "tag").stdout)

    def test_mgba_publication_requires_unique_matching_prestrip_pin(self):
        candidate, identity = self.root / "candidate", self.root / "identity.java"
        target = self.root / "production/input.so"
        candidate.write_bytes(b"fixture")
        digest = hashlib.sha256(candidate.read_bytes()).hexdigest()
        declaration = f'static final String MGBA_UNSTRIPPED_INPUT_SHA256 = "{digest}";\n'
        identity.write_text(declaration)
        self.helper("plump_publish_mgba_input", candidate, identity, target)
        self.assertEqual(target.read_bytes(), b"fixture")
        candidate.write_bytes(b"different")
        r = self.helper("plump_publish_mgba_input", candidate, identity, target, check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("Production input left untouched", r.stderr)
        self.assertEqual(target.read_bytes(), b"fixture")
        identity.write_text(declaration * 2)
        r = self.helper("plump_publish_mgba_input", candidate, identity, target, check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("missing or ambiguous", r.stderr)
        self.assertEqual(target.read_bytes(), b"fixture")

    def test_mgba_entry_preserves_pinned_input_on_short_or_corrupt_copy(self):
        # Run the real entrypoint and publisher with an inert local Git donor,
        # fake compiler output and an install fault confined to this fixture.
        revision = self.git("rev-parse", "HEAD").stdout.strip()
        helper = self.scripts / HELPER.name
        text = helper.read_text()
        changed = 0
        rows = text.splitlines(keepends=True)
        for index, row in enumerate(rows):
            if row.startswith("plump_pinned_mgba="):
                rows[index] = f"plump_pinned_mgba={revision}\n"
                changed += 1
        self.assertEqual(changed, 1)
        helper.write_text("".join(rows))

        payload = b"synthetic pinned mGBA input" * 512
        candidate = self.root / "compiled fixture.bin"
        candidate.write_bytes(payload)
        digest = hashlib.sha256(payload).hexdigest()
        project = self.scripts.parent
        identity = project / "app/src/main/java/dev/plump/emulator/PinnedCheckpointIdentity.java"
        identity.parent.mkdir(parents=True)
        identity.write_text(f'static final String MGBA_UNSTRIPPED_INPUT_SHA256 = "{digest}";\n')
        cmake = Path(self.env["ANDROID_SDK_ROOT"]) / "cmake/3.22.1/bin/cmake"
        cmake.write_text('#!/bin/sh\nif [ "$1" = --build ]; then\n'
                         '    cp -- "$FAKE_CMAKE_OUTPUT" "$2/mgba_libretro.so" || exit\nfi\n')
        cmake.chmod(0o755)
        install = self.root / "install"
        install.write_text('#!/bin/bash\nset -eu\n'
                           'case "$COPY_FAULT" in\n'
                           '  short) ulimit -f 1; exec "$REAL_INSTALL" "$@" ;;\n'
                           '  corrupt) printf "wrong copy" > "${!#}" ;;\n'
                           '  none) exec "$REAL_INSTALL" "$@" ;;\n'
                           '  *) exit 91 ;;\n'
                           'esac\n')
        install.chmod(0o755)
        entry = self.scripts / ENTRIES[0]
        target = project / "app/src/main/jniLibs/arm64-v8a/libmgba_libretro.so"
        target.parent.mkdir(parents=True)
        real_install = shutil.which("install")
        self.assertIsNotNone(real_install)
        env = dict(self.env, PATH=str(self.root) + os.pathsep + self.env["PATH"],
                   PLUMP_MGBA_SOURCE=str(self.up), FAKE_CMAKE_OUTPUT=str(candidate), REAL_INSTALL=real_install)
        for fault in ("short", "corrupt"):
            with self.subTest(fault=fault):
                target.write_bytes(payload)
                result = self.cmd("bash", entry, env=dict(env, COPY_FAULT=fault), check=False)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(hashlib.sha256(target.read_bytes()).hexdigest(), digest)
                self.assertEqual(list(target.parent.iterdir()), [target])

        target.write_bytes(b"stale fixture")
        installed = self.cmd("bash", entry, env=dict(env, COPY_FAULT="none"), check=False)
        self.assertEqual(installed.returncode, 0, installed.stderr)
        self.assertEqual(target.read_bytes(), payload)
        self.assertEqual(list(target.parent.iterdir()), [target])

    def test_missing_or_wrong_ndk_revision_stops_both_entries_before_git(self):
        props = self.ndk / "source.properties"
        trace = self.root / "git.trace"
        env = dict(self.env, GIT_TRACE=str(trace))
        for metadata in (None, "Pkg.Desc = Android NDK", "Pkg.Revision = 29.0.0",
                         "Pkg.Revision = 28.2.13676358\nPkg.Revision = 29.0.0"):
            if metadata is None:
                props.unlink()
            else:
                props.write_text(metadata + "\n")
            for name in ENTRIES:
                with self.subTest(entry=name, metadata=metadata):
                    r = self.cmd("bash", self.scripts / name, env=env, check=False)
                    self.assertNotEqual(r.returncode, 0)
                    self.assertIn("Android NDK", r.stderr)
                    self.assertIn("28.2.13676358", r.stderr)
                    self.assertFalse(trace.exists())

    def test_nonempty_fetchcontent_override_stops_before_fetch_or_configure(self):
        cache = self.scripts.parent / "app/build/p3-melonds-repro-android/CMakeCache.txt"
        cache.parent.mkdir(parents=True)
        trace = self.root / "git.trace"
        for name in ("MELONDS", "LIBRETRO-COMMON", "EMBED-BINARIES", "SPAN-LITE"):
            with self.subTest(name=name):
                key = "FETCHCONTENT_SOURCE_DIR_" + name
                contents = f"{key}:PATH=/temporary/alternate source\r\n"
                cache.write_bytes(contents.encode())
                r = self.cmd("bash", self.scripts / ENTRIES[1],
                             env=dict(self.env, GIT_TRACE=str(trace)), check=False)
                self.assertNotEqual(r.returncode, 0)
                self.assertIn(key + " overrides a pinned source", r.stderr)
                self.assertEqual(cache.read_bytes(), contents.encode())
                self.assertFalse(trace.exists())

    def test_configure_disables_tracy_and_rechecks_result_before_compiling(self):
        # Substitute just the adapter SHA in this disposable script copy; the
        # real public pin is covered independently by the entry-point test.
        self.prepare()
        entry = self.scripts / ENTRIES[1]
        original = entry.read_text()
        public_pin = "f394adbacb5722ee97c1b37c8064da9a25818310"
        self.assertEqual(original.count(public_pin), 1)
        entry.write_text(original.replace(public_pin, self.pin))
        cache = self.scripts.parent / "app/build/p3-melonds-repro-android/CMakeCache.txt"
        cache.parent.mkdir(parents=True)
        cache.write_text("FETCHCONTENT_SOURCE_DIR_LIBRETRO-COMMON:PATH=\nTRACY_ENABLE:BOOL=ON\n")
        args = self.root / "configure-args"
        fake = Path(self.env["ANDROID_SDK_ROOT"]) / "cmake/3.22.1/bin/cmake"
        fake.write_text("#!/bin/sh\n"
                        "printf '%s\\n' \"$@\" >> \"$ARGS_FILE\"\n"
                        "echo 'FETCHCONTENT_SOURCE_DIR_ZLIB:PATH=/elsewhere' > \"$CACHE_FILE\"\n")
        fake.chmod(0o755)
        env = dict(self.env, PATH=str(self.root) + os.pathsep + self.env["PATH"],
                   PLUMP_MELONDS_DS_SOURCE=str(self.cache), ARGS_FILE=str(args), CACHE_FILE=str(cache))
        r = self.cmd("bash", entry, env=env, check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("FETCHCONTENT_SOURCE_DIR_ZLIB overrides a pinned source", r.stderr)
        options = args.read_text().splitlines()
        self.assertIn("-DTRACY_ENABLE=OFF", options)
        self.assertEqual(sum("_REPOSITORY_TAG=" in a for a in options), 11)
        self.assertNotIn("--build", options)

    def test_ds_jni_pin_never_overwrites_an_accepted_input_on_mismatch(self):
        candidate, identity = self.root / "stripped", self.root / "identity.java"
        target = self.root / "production/input.so"
        pin = hashlib.sha256(b"accepted").hexdigest()
        declaration = f'static final String MELONDS_UNSTRIPPED_INPUT_SHA256 = "{pin}";\n'
        identity.write_text(declaration)
        candidate.write_bytes(b"not approved")
        call = lambda: self.helper("plump_publish_melonds_input", candidate, identity, target, check=False)
        self.assertNotEqual(call().returncode, 0)
        self.assertFalse(target.parent.exists())
        target.parent.mkdir()
        target.write_bytes(b"existing input")
        self.assertNotEqual(call().returncode, 0)
        self.assertEqual(target.read_bytes(), b"existing input")
        candidate.write_bytes(b"accepted")
        identity.write_text(declaration * 2)
        self.assertNotEqual(call().returncode, 0)
        self.assertEqual(target.read_bytes(), b"existing input")
        identity.write_text(declaration)
        self.assertEqual(call().returncode, 0)
        self.assertEqual(target.read_bytes(), b"accepted")
        self.assertEqual(list(target.parent.iterdir()), [target])

    def test_real_entries_request_exact_public_shas_without_owner_cache(self):
        # Route the official public remotes to our fixture, which cannot have
        # these SHAs. This tests each real entry point up to the fetch boundary
        # without network access, native compilation, a phone or signing keys.
        trace = self.root / "git.trace"
        env = dict(self.env, GIT_TRACE=str(trace))
        entries = [
            ("build-mgba-arm64.sh", "https://github.com/mgba-emu/mgba.git",
             "d58ea8a86f30598fbf3958585de3d33028535072", "mgba"),
            ("build-melonds-ds-arm64.sh", "https://github.com/JesseTG/melonds-ds.git",
             "f394adbacb5722ee97c1b37c8064da9a25818310", "melonds-ds"),
        ]
        for entry, remote, revision, cache_name in entries:
            with self.subTest(entry=entry):
                self.cmd("git", "config", "--global", "--add",
                         f"url.{self.up.as_uri()}.insteadOf", remote)
                trace.write_text("")
                r = self.cmd("bash", self.scripts / entry, env=env, check=False)
                self.assertNotEqual(r.returncode, 0)
                self.assertIn("could not fetch pinned revision " + revision, r.stderr)
                self.assertIn("git-upload-pack", trace.read_text())
                self.assertFalse((self.home / "cache/plump/upstream" / cache_name).exists())


if __name__ == "__main__":
    unittest.main()
