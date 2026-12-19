"""Verify the cold and warm JVM bootstrap paths without network access."""

import hashlib
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import ci_inputs
import maven_inputs


class BootstrapTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.archive = self.root / "cache/maven-inputs.zip"
        self.output = self.root / "repository"
        self.name = "org/example/lib/1.0/lib-1.0.jar"
        self.data = b"stand-in"
        self.pin = hashlib.sha256(self.data).hexdigest()
        self.source = self.root / "fixture"
        self.source.write_bytes(self.data)
        self.digest = ci_inputs.write({self.name: self.source}, self.root / "example.zip")
        self.inventory = self.root / "lock"
        self.inventory.write_text(self.digest + "  maven-inputs.zip\n" + self.pin + "  " + self.name + "\n")
        replace = patch.object(maven_inputs, "INVENTORY", self.inventory)
        replace.start()
        self.addCleanup(replace.stop)

    def test_exact_restore_and_verified_miss_have_identical_contents(self):
        with patch.object(maven_inputs, "download", return_value=self.data) as fetch:
            maven_inputs.stage(self.archive, self.output, "")
            second = self.root / "new"
            maven_inputs.stage(self.archive, second, "true")
            fetch.assert_called_once()
            self.assertEqual(fetch.call_args.args[-1], self.name)
        self.assertEqual((self.output / self.name).read_bytes(), self.data)
        self.assertEqual((second / self.name).read_bytes(), self.data)
        self.assertEqual(hashlib.sha256(self.archive.read_bytes()).hexdigest(), self.digest)

    def test_never_download_on_partial_hit_stale_destination_or_substitution(self):
        with patch.object(maven_inputs, "download") as fetch:
            for hit in ("true", "false", "partial"):
                with self.assertRaises(RuntimeError):
                    maven_inputs.stage(self.archive, self.output, hit)
            self.archive.parent.mkdir()
            self.archive.write_bytes(b"corrupt")
            for hit in ("", "true", "false"):
                with self.assertRaises(RuntimeError):
                    maven_inputs.stage(self.archive, self.output, hit)
            self.archive.unlink()
            self.archive.symlink_to(self.root / "example.zip")
            with self.assertRaises(RuntimeError):
                maven_inputs.stage(self.archive, self.output, "true")
            self.archive.unlink()
            self.output.mkdir()
            with self.assertRaises(RuntimeError):
                maven_inputs.stage(self.archive, self.output, "")
            fetch.assert_not_called()

    def test_unlisted_or_replaced_inputs_fail_even_if_outer_hash_matches(self):
        self.archive.parent.mkdir()
        for extra in ("init.gradle", self.name.replace("lib-1.0.jar", "lib-1.0.pom")):
            digest = ci_inputs.write({self.name: self.source, extra: self.source}, self.archive)
            self.inventory.write_text(digest + "  maven-inputs.zip\n" + self.pin + "  " + self.name + "\n")
            with self.assertRaises(RuntimeError):
                maven_inputs.stage(self.archive, self.output, "true")
            self.assertFalse(self.output.exists())
            self.archive.unlink()
        self.inventory.write_text(self.digest + "  maven-inputs.zip\n" + "e" * 64 + "  " + self.name + "\n")
        (self.root / "example.zip").rename(self.archive)
        with self.assertRaises(RuntimeError):
            maven_inputs.stage(self.archive, self.output, "true")
        self.assertFalse(self.output.exists())

    def test_bad_inventory_or_bytes_never_reach_maven(self):
        valid = self.inventory.read_text()
        with patch.object(maven_inputs, "download", return_value=b"substituted"):
            with self.assertRaises(RuntimeError):
                maven_inputs.stage(self.archive, self.output, "")
        for pathname in ("../lib.jar", "com/avatcado/lib/1.0/lib-1.0.jar", "org/data/settings.xml",
                         "file:///etc", "org/group/module/1.0/module-1.0.gradle", "org/a/../lib/1.0/lib-1.0.jar"):
            self.inventory.write_text(valid.replace(self.name, pathname))
            with self.assertRaises(RuntimeError):
                maven_inputs.pins()
        self.inventory.write_text(valid + valid.splitlines()[1] + "\n")
        with self.assertRaises(RuntimeError):
            maven_inputs.pins()
        self.assertFalse(self.output.exists())

    def _response(self, status=200):
        response = Mock(status=status)
        response.getheader.return_value = str(len(self.data))
        response.read.return_value = self.data
        return response

    def _multiple_files(self):
        names = [self.name, self.name.replace(".jar", ".pom"), self.name.replace("1.0", "2.0")]
        digest = ci_inputs.write({name: self.source for name in names}, self.root / "multiple.zip")
        self.inventory.write_text(digest + "  maven-inputs.zip\n" + "".join(
            self.pin + "  " + name + "\n" for name in names
        ))
        return names

    def test_one_paced_connection_for_a_miss_and_none_for_a_later_hit(self):
        names = self._multiple_files()
        with patch.object(maven_inputs.http.client, "HTTPSConnection") as factory, patch("time.sleep") as delay:
            client = factory.return_value
            client.getresponse.side_effect = [self._response() for _ in names]
            maven_inputs.stage(self.archive, self.output, "")
            maven_inputs.stage(self.archive, self.root / "hit", "true")
            factory.assert_called_once_with("repo.maven.apache.org", timeout=30)
            self.assertEqual(len(client.request.call_args_list), len(names))
            for send, name in zip(client.request.call_args_list, names):
                self.assertEqual(send.args, ("GET", "/maven2/" + name))
                self.assertEqual(send.kwargs, {"headers": {"User-Agent": "Avatcado-Kotlin-CI/1.0"}})
            self.assertEqual([delay.args for delay in delay.call_args_list], [(0.65,), (0.65,)])
            client.close.assert_called_once()

    def test_download_rejects_redirects_and_throttling_without_retries(self):
        self._multiple_files()
        for status in (307, 429, 503):
            with self.subTest(status=status), patch.object(maven_inputs.http.client, "HTTPSConnection") as factory, \
                 patch("time.sleep") as delay:
                directory = self.root / str(status)
                response = self._response(status)
                client = factory.return_value
                client.getresponse.side_effect = [self._response(), response]
                with self.assertRaises(RuntimeError) as error:
                    maven_inputs.stage(directory / "maven-inputs.zip", self.output, "")
                if status == 429:
                    self.assertIn("rate limited", str(error.exception))
                self.assertFalse(self.output.exists())
                self.assertEqual(list(directory.iterdir()), [])
                response.read.assert_not_called()
                delay.assert_called_once_with(0.65)
                factory.assert_called_once()
                self.assertEqual(client.request.call_count, 2)
                client.close.assert_called_once()

    def test_interrupted_or_truncated_transfer_cannot_stage_partial_inputs(self):
        self._multiple_files()
        for index, interrupted in enumerate((ConnectionResetError(), TimeoutError(), b"short",
                                            maven_inputs.http.client.IncompleteRead(b"short"))):
            with self.subTest(case=index), patch.object(maven_inputs.http.client, "HTTPSConnection") as factory, \
                 patch("time.sleep") as delay:
                directory = self.root / str(index)
                response = self._response()
                if isinstance(interrupted, bytes):
                    response.read.return_value = interrupted
                else:
                    response.read.side_effect = interrupted
                client = factory.return_value
                client.getresponse.side_effect = [self._response(), response]
                with self.assertRaises(RuntimeError):
                    maven_inputs.stage(directory / "maven-inputs.zip", self.output, "")
                self.assertFalse(self.output.exists())
                self.assertEqual(list(directory.iterdir()), [])
                self.assertEqual(client.request.call_count, 2)
                delay.assert_called_once_with(0.65)
                client.close.assert_called_once()

    def test_bootstrap_budget_leaves_time_for_the_full_build(self):
        self._multiple_files()
        with patch.object(maven_inputs.http.client, "HTTPSConnection") as factory, patch("time.sleep"), \
             patch("time.monotonic", side_effect=[0, 0, 470]):
            client = factory.return_value
            client.getresponse.return_value = self._response()
            with self.assertRaisesRegex(RuntimeError, "time budget"):
                maven_inputs.stage(self.archive, self.output, "")
            client.request.assert_called_once()
            client.close.assert_called_once()
            self.assertFalse(self.output.exists())
            self.assertFalse(self.archive.exists())
        self.assertLess(216 * 0.65 + 30, 8 * 60)

    def test_workflow_build_and_save_authority(self):
        text = (Path(__file__).resolve().parents[1] / ".github/workflows/ci.yml").read_text()
        core, matrix = text.split("\n  verify:\n")
        self.assertIn("options=(-o -B -ntp -N", core)
        self.assertIn("git -C .build/java rev-parse HEAD", core)
        self.assertIn('tests/verify_core.py "${source[@]}"', core)
        self.assertLess(core.index("tests/maven_inputs.py"), core.index("mvn "))
        self.assertLess(core.index("tests/consumer.py"), core.index("actions/cache/save@"))
        self.assertIn("github.event_name == 'push'", core)
        self.assertIn("github.ref == 'refs/heads/main'", core)
        self.assertIn("github.ref_protected", core)
        self.assertNotIn("restore-keys", core)
        self.assertNotIn("actions/cache", matrix)


if __name__ == "__main__":
    unittest.main()
