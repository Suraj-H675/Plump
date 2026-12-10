"""Host-only checks for the CMake/Clang translation-unit argument boundary."""
from pathlib import Path
import subprocess
import tempfile
import unittest

LAUNCHER = Path(__file__).resolve().parents[2] / "scripts/melonds-compile-source.sh"


class CompilerInputTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="DS compiler test ")
        self.addCleanup(self.tmp.cleanup)
        root = Path(self.tmp.name)
        self.frontend, self.deps, self.build = (root / n for n in ("source", "deps", "build"))
        for path in (self.frontend, self.deps, self.build):
            path.mkdir()
        self.echo_args = ["printf", r"%s\0"]

    def run_launcher(self, args, cwd=None):
        return subprocess.run(
            ["bash", LAUNCHER, self.build, self.frontend, self.deps, *self.echo_args, *args],
            cwd=cwd or self.build, capture_output=True, text=True, check=False,
        )

    def test_rewrites_only_the_exact_source_operand(self):
        for root, prefix in ((self.frontend, "../source"), (self.deps, "../deps"),
                             (self.build, ".")):
            with self.subTest(root=root.name):
                directory = root / "nested includes"
                directory.mkdir()
                path = directory / "hello $unit.cpp"
                path.touch()
                flags = ["-I", str(directory), "-MF", str(self.build / "deps file"),
                         "-MT", "target object", "-o", str(self.build / "output object"), "-c"]
                result = self.run_launcher([*flags, str(path)])
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.split("\0")[:-1], [*flags, f"{prefix}/nested includes/{path.name}"])

    def test_rejects_unknown_confusable_and_symlinked_sources(self):
        owner = self.frontend.with_name("source-unrelated")
        owner.mkdir()
        outside = owner / "source.cpp"
        outside.touch()
        link = self.frontend / "alias.cpp"
        link.symlink_to(outside)
        for spelling in (outside, link, f"{self.frontend}/../{owner.name}/source.cpp"):
            result = self.run_launcher(["-c", str(spelling)])
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, "")

    def test_does_not_treat_a_link_or_different_working_directory_as_compile(self):
        src = self.frontend / "source.c"
        src.touch()
        for args, cwd in ((["-o", str(src)], self.build), (["-c", str(src)], self.frontend)):
            result = self.run_launcher(args, cwd)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, "")


if __name__ == "__main__":
    unittest.main()
