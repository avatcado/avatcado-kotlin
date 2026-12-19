"""Negative checks for a locally staged candidate. No registrations or credentials required."""

import hashlib
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from unittest.mock import patch

import verify_core
from consumer import build_sdk, verify_abi, verify_artifacts, verify_reports


class GradleResolutionTest(unittest.TestCase):
    def test_dependabot_includes_the_public_registry_without_credentials(self):
        config = (Path(__file__).resolve().parents[1] / ".github/dependabot.yml").read_text()
        self.assertIn("type: maven-repository\n    url: https://www.avatcado.com/maven", config)
        self.assertIn("package-ecosystem: gradle\n    registries: [avatcado-maven]", config)
        self.assertNotRegex(config, r"(password|token|username|ignore|replaces-base):")

    def result(self, code, output):
        return subprocess.CompletedProcess(["gradlew"], code, stdout=output)

    def setUp(self):
        self.command = ["gradlew", "clean", "check", "publishSdkPublicationToVerificationRepository"]
        self.missing = (
            "Plugin [id: 'org.jetbrains.kotlin.jvm', version: '2.4.21'] was not found in any of the following sources:\n"
            "- Plugin Repositories (could not resolve plugin artifact "
            "'org.jetbrains.kotlin.jvm:org.jetbrains.kotlin.jvm.gradle.plugin:2.4.21')\n"
        )

    def test_one_delayed_retry_before_any_task_runs(self):
        with patch("consumer.subprocess.run", side_effect=[self.result(1, self.missing), self.result(0, "OK")]) as run, \
             patch("consumer.time.sleep") as sleep, patch("builtins.print"):
            build_sdk(self.command, {"CI": "true"})
            self.assertEqual(run.call_count, 2)
            self.assertEqual(run.call_args_list[0], run.call_args_list[1])
            sleep.assert_called_once_with(30)

    def test_resolution_failure_cannot_turn_into_success(self):
        with patch("consumer.subprocess.run", return_value=self.result(1, self.missing)) as run, \
             patch("consumer.time.sleep"), patch("builtins.print"):
            with self.assertRaises(subprocess.CalledProcessError):
                build_sdk(self.command, {"CI": "true"})
            self.assertEqual(run.call_count, 2)

    def test_no_retry_after_gradle_starts_or_on_other_failures(self):
        for command, output, env in (
            (self.command, "> Task :test FAILED\n" + self.missing, {"CI": "true"}),
            (self.command, "Kotlin compilation failed", {"CI": "true"}),
            (self.command, self.missing.replace("kotlin.jvm", "other"), {"CI": "true"}),
            (self.command, self.missing, {}),
            ([*self.command, "--offline"], self.missing, {"CI": "true"}),
        ):
            with self.subTest(output=output), patch("builtins.print"), \
                 patch("consumer.subprocess.run", return_value=self.result(1, output)) as run:
                with self.assertRaises(subprocess.CalledProcessError):
                    build_sdk(command, env)
                run.assert_called_once()


class CoreInputTest(unittest.TestCase):
    def test_application_and_library_restrict_the_avatcado_repository(self):
        project = Path(__file__).resolve().parents[1]
        for file in ("README.md", "examples/checkout/build.gradle.kts", "build.gradle.kts"):
            with self.subTest(file=file):
                text = (project / file).read_text()
                self.assertIn("exclusiveContent {", text)
                self.assertIn('uri("https://www.avatcado.com/maven")', text)
                self.assertIn('includeGroup("com.avatcado")', text)
                self.assertIn("mavenCentral", text)

    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.repo = self.root / "repository"
        self.output = self.root / "verified"
        catalog = {}
        for relative in verify_core.FILES:
            data = f"synthetic {relative}".encode()
            artifact = self.repo / relative
            artifact.parent.mkdir(parents=True, exist_ok=True)
            artifact.write_bytes(data)
            catalog[relative] = hashlib.sha256(data).hexdigest()
        approved = patch.object(verify_core, "pins", return_value=catalog)
        approved.start()
        self.addCleanup(approved.stop)

    def _download(self, replies, relative=verify_core.BINARY):
        from unittest.mock import Mock

        clients = []
        for status, location, data in replies:
            response = Mock(status=status)
            response.getheader.side_effect = lambda name, default=None, url=location: (
                url if name.lower() == "location" else default
            )
            response.read.return_value = data
            client = Mock()
            client.getresponse.return_value = response
            clients.append(client)
        with patch.object(verify_core.http.client, "HTTPSConnection", side_effect=clients) as connect:
            try:
                result = verify_core.download(relative)
            finally:
                for client in clients[:connect.call_count]:
                    client.close.assert_called_once_with()
            return result, [call.args[0] for call in connect.call_args_list], clients

    def test_release_download_uses_only_the_pinned_route_without_credentials(self):
        for relative in verify_core.FILES:
            with self.subTest(relative=relative):
                github = "https://github.com/avatcado/avatcado-java/releases/download/v0.1.0/" + Path(relative).name
                cdn = "https://release-assets.githubusercontent.com"
                path = "/github-production-release-asset/1503244227/039761c3-527c-4746-93a4-4a12dac8a6ac?sig=test%2Bfixture"
                body = (self.repo / relative).read_bytes()
                result, hosts, clients = self._download([
                    (307, github, b""),
                    (302, cdn + path, b""),
                    (200, None, body),
                ], relative)
                self.assertEqual(result, body)
                self.assertEqual(hosts, ["www.avatcado.com", "github.com", "release-assets.githubusercontent.com"])
                clients[0].request.assert_called_once_with("GET", "/maven/" + relative)
                clients[1].request.assert_called_once_with("GET", github.removeprefix("https://github.com"))
                clients[2].request.assert_called_once_with("GET", path)

    def test_release_download_rejects_ambiguous_destinations_and_oversized_content(self):
        github = "https://github.com/avatcado/avatcado-java/releases/download/v0.1.0/avatcado-jvm-core-0.1.0.jar"
        cdn = ("https://release-assets.githubusercontent.com/github-production-release-asset/"
               "1503244227/039761c3-527c-4746-93a4-4a12dac8a6ac?sig=private-query")
        first = (307, github, b"")
        second = (302, cdn, b"")
        for location in [
            None, github + "#bad", github + "?query", github.replace("/v0.1.0/", "/latest/"),
            github.replace("https:", "http:"), github.replace("/avatcado/", "/another/"),
        ]:
            with self.subTest(location=location):
                with self.assertRaises(RuntimeError):
                    self._download([(307, location, b"")])
        for location in [
            None, github, cdn + "#bad", cdn.replace("https:", "http:"),
            cdn.replace(".com/", ".com.example/"), cdn.replace(".com/", ".com:443/"),
            cdn.replace("https://", "https://user@"), cdn.replace("1503244227", "99"),
            cdn.replace("039761c3-", "../"), cdn + "\r\nLocation: forged",
        ]:
            with self.subTest(second_hop=True):
                with self.assertRaises(RuntimeError) as rejected:
                    self._download([first, (302, location, b"")])
                self.assertNotIn("private-query", str(rejected.exception))
        for replies in [
            [(200, None, b"unreviewed")], [(429, None, b"")],
            [first, second, second], [first, second, (200, None, bytes(verify_core.LIMIT + 1))],
        ]:
            with self.assertRaises(RuntimeError):
                self._download(replies)
        with self.assertRaises(RuntimeError):
            self._download([], "../different.jar")

    def test_digest_required_before_staging_or_using_a_gateway(self):
        verify_core.stage(self.output, self.repo)
        verify_core.verify_repository(self.output)
        jar = self.output / verify_core.BINARY
        verify_core.verify_gateway(jar.parent)
        jar.write_bytes(b"modified")
        with self.assertRaises(RuntimeError):
            verify_core.verify_gateway(jar.parent)
        with self.assertRaises(RuntimeError):
            verify_core.verify_repository(self.output)

    def test_bad_sources_never_produce_a_repository(self):
        for relative in verify_core.FILES:
            artifact = self.repo / relative
            saved = artifact.read_bytes()
            artifact.write_bytes(b"modified")
            with self.assertRaises(RuntimeError):
                verify_core.stage(self.output, self.repo)
            self.assertFalse(self.output.exists())
            artifact.write_bytes(saved)
        jar = self.repo / verify_core.BINARY
        copied = self.root / "untrusted.jar"
        jar.rename(copied)
        jar.symlink_to(copied)
        with self.assertRaises(RuntimeError):
            verify_core.stage(self.output, self.repo)

    def test_registry_mode_requires_the_same_independent_checks(self):
        with patch.object(verify_core, "download", return_value=b"unexpected"):
            with self.assertRaises(RuntimeError):
                verify_core.stage(self.output)
            self.assertFalse(self.output.exists())
        with patch.object(
            verify_core, "download", side_effect=lambda name: (self.repo / name).read_bytes()
        ):
            verify_core.stage(self.output)
        verify_core.verify_repository(self.output)

    def test_matrix_handoff_rechecks_fresh_inputs_before_gradle(self):
        verify_core.stage(self.output, self.repo)
        # Gradle must never see unchecked module metadata from the download.
        extra = (self.output / verify_core.BINARY).with_suffix(".module")
        extra.write_bytes(b"unexpected metadata")
        fresh = self.root / "job"
        verify_core.stage(fresh, self.output)
        self.assertEqual(
            {path.relative_to(fresh).as_posix() for path in fresh.rglob("*") if path.is_file()},
            set(verify_core.FILES),
        )
        with self.assertRaises(RuntimeError):
            verify_core.stage(fresh, self.output)
        for relative in verify_core.FILES:
            with self.subTest(relative=relative):
                artifact = self.output / relative
                saved = artifact.read_bytes()
                artifact.unlink()
                with self.assertRaises(RuntimeError):
                    verify_core.stage(self.root / "incomplete", self.output)
                self.assertFalse((self.root / "incomplete").exists())
                artifact.write_bytes(saved)

    def test_unexpected_gateway_artifacts_and_mutable_paths_fail(self):
        jar = self.repo / verify_core.BINARY
        extra = jar.parent / "avatcado-jvm-core-0.1.1.jar"
        extra.write_bytes(jar.read_bytes())
        with self.assertRaises(RuntimeError):
            verify_core.verify_gateway(jar.parent)
        alias = self.root / "core.jar"
        alias.symlink_to(jar)
        with self.assertRaises(RuntimeError):
            verify_core.verify_binary(alias)


class CandidateTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def test_substituted_response_checks(self):
        with tempfile.TemporaryDirectory() as work:
            for name in (
                "Contract",
                "Gateway",
                "Offline",
                "Reliability",
                "Signature",
                "Validation",
                "Response",
            ):
                suite = ET.Element("testsuite", errors="0", failures="0", skipped="0", tests="60")
                for index in range(60):
                    ET.SubElement(suite, "testcase", name=f"substitute-{index}")
                report = Path(work) / f"TEST-com.avatcado.kotlin.{name}Test.xml"
                ET.ElementTree(suite).write(report)
            with self.assertRaisesRegex(RuntimeError, "Response"):
                verify_reports(Path(work))

    def test_missing_suite(self):
        with self.assertRaises(RuntimeError):
            verify_reports(self.root)

    def test_skipped_test(self):
        for suite in (
            "Contract",
            "Gateway",
            "Offline",
            "Reliability",
            "Signature",
            "Validation",
        ):
            skipped = "1" if suite == "Gateway" else "0"
            path = self.root / f"TEST-com.avatcado.kotlin.{suite}Test.xml"
            ET.ElementTree(
                ET.Element("testsuite", tests="60", skipped=skipped, errors="0", failures="0")
            ).write(path)
        with self.assertRaisesRegex(RuntimeError, "Gateway"):
            verify_reports(self.root)

    def test_corrupted_jar(self):
        module = self.root / "0.1.0"
        module.mkdir()
        (module / "avatcado-kotlin-0.1.0.pom").write_text("""
          <project><groupId>com.avatcado</groupId><artifactId>avatcado-kotlin</artifactId><version>0.1.0</version>
          <developers><developer><name>Remco de Jongh</name></developer></developers>
          <licenses><license><name>MIT License</name></license></licenses>
          <dependencies><dependency><artifactId>avatcado-jvm-core</artifactId></dependency>
          <dependency><artifactId>kotlin-stdlib</artifactId></dependency>
          <dependency><artifactId>kotlinx-coroutines-core-jvm</artifactId></dependency></dependencies></project>
        """)
        (module / "avatcado-kotlin-0.1.0.jar").write_bytes(b"damaged")
        with self.assertRaises(zipfile.BadZipFile):
            verify_artifacts(self.root)

    def test_abi_change(self):
        baseline = self.root / "baseline.api"
        current = self.root / "current.api"
        baseline.write_text("public class Checkout")
        current.write_text("public class Changed")
        with self.assertRaises(RuntimeError):
            verify_abi(baseline, current)


if __name__ == "__main__":
    unittest.main()
