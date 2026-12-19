"""Fail closed at the boundary between the dependency producer and the JVM matrix."""

import hashlib
import stat
import tempfile
import unittest
import warnings
from pathlib import Path
from zipfile import ZipFile, ZipInfo

import ci_inputs


class InputsTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        base = Path(work.name)
        self.source = base / "modules-2"
        self.archive = base / "dependencies.zip"
        self.cache = base / "cache"
        self.jar = "files-2.1/org.example/lib/1.0/" + "a" * 40 + "/lib-1.0.jar"
        self.metadata = "metadata-2.107/module-metadata.bin"
        for name in (self.jar, self.metadata, "gc.properties", "modules-2.lock"):
            file = self.source / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(b"fixture")

    def test_digest_precedes_open_and_restore_is_fresh(self):
        digest = ci_inputs.prepare(self.source, self.archive)
        self.assertEqual(digest, hashlib.sha256(self.archive.read_bytes()).hexdigest())
        ci_inputs.restore(self.archive, self.cache, digest)
        extracted = [p for p in self.cache.rglob("*") if p.is_file()]
        self.assertEqual({p.relative_to(self.cache / "modules-2").as_posix() for p in extracted}, {self.jar, self.metadata})
        for item in extracted:
            self.assertEqual(item.read_bytes(), b"fixture")
            self.assertFalse(item.stat().st_mode & 0o222)
        with self.assertRaises(RuntimeError):
            ci_inputs.restore(self.archive, self.cache, digest)

    def test_mismatch_and_changed_bytes_never_reach_gradle(self):
        digest = ci_inputs.prepare(self.source, self.archive)
        for expected in ("", "0" * 64, digest.upper(), digest + "\n"):
            with self.assertRaises(RuntimeError):
                ci_inputs.restore(self.archive, self.cache, expected)
        self.archive.write_bytes(self.archive.read_bytes() + b"bad")
        with self.assertRaises(RuntimeError):
            ci_inputs.restore(self.archive, self.cache, digest)
        self.assertFalse(self.cache.exists())

    def test_even_a_matching_digest_cannot_install_scripts_links_or_project_outputs(self):
        for name in (
            self.jar,
            "../outside",
            "/tmp/escape",
            "init.d/build.gradle",
            "gradle.properties",
            self.jar.replace("org.example", "com.avatcado"),
            self.jar.replace("lib-1.0.jar", "init.gradle"),
            self.jar.replace("lib-1.0.jar", "lib-1.0.jar/other"),
            self.jar.replace("/", "\\"),
            self.jar.replace("lib-1.0.jar", "lib-1.0.pom"),
        ):
            with self.subTest(name=name), warnings.catch_warnings():
                warnings.simplefilter("ignore", UserWarning)
                ci_inputs.prepare(self.source, self.archive)
                with ZipFile(self.archive, "a") as out:
                    info = ZipInfo(name)
                    mode = stat.S_IFLNK if name.endswith(".pom") else stat.S_IFREG
                    info.external_attr = (mode | 0o644) << 16
                    out.writestr(info, b"wrong")
                digest = hashlib.sha256(self.archive.read_bytes()).hexdigest()
                with self.assertRaises(RuntimeError):
                    ci_inputs.restore(self.archive, self.cache, digest)
                self.assertFalse(self.cache.exists())
                self.archive.unlink()

    def test_missing_metadata_and_symlinks_are_rejected_at_source(self):
        entry = self.source / self.metadata
        entry.unlink()
        with self.assertRaises(RuntimeError):
            ci_inputs.prepare(self.source, self.archive)
        self.assertFalse(self.archive.exists())
        entry.symlink_to(self.source / self.jar)
        with self.assertRaises(RuntimeError):
            ci_inputs.prepare(self.source, self.archive)
        self.assertFalse(self.archive.exists())

    def test_workflow_binds_this_attempt_and_runs_every_gate_offline(self):
        workflow = (Path(__file__).resolve().parents[1] / ".github/workflows/ci.yml").read_text()
        producer, matrix = workflow.split("\n  verify:\n")
        bundle = "verified-kotlin-inputs-${{ github.run_id }}-${{ github.run_attempt }}"
        for job in (producer, matrix):
            self.assertIn(bundle, job)
            self.assertIn("cache-disabled: true", job)
            self.assertIn("tests/verify_core.py", job)
        self.assertIn("outputs.digest", producer)
        self.assertIn("needs.core.outputs.inputs", matrix)
        self.assertIn("GRADLE_RO_DEP_CACHE:", matrix)
        self.assertIn('java: ["17", "21", "25"]', matrix)
        self.assertIn("tests/consumer.py --offline --core", matrix)
        self.assertIn("tests/test_gates.py", matrix)
        self.assertIn("tests/test_inputs.py", matrix)
        self.assertEqual(matrix.count("digest-mismatch: error"), 2)
        self.assertLess(matrix.index("tests/ci_inputs.py restore"), matrix.index("tests/consumer.py"))
        self.assertIn("matrix.java == '21'", matrix)
        self.assertIn("tests/verify_core.py --binary", matrix)


if __name__ == "__main__":
    unittest.main()
