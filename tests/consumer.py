"""Stage locally, check the artifacts, then install into an external Gradle application."""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

import verify_core

ROOT = Path(__file__).resolve().parents[1]
REPO = ROOT / "build" / "repository"
MODULE = REPO / "com" / "avatcado" / "avatcado-kotlin"


RESPONSE_CHECKS = {
    "adapter cancellation leaves the caller active and never retries()",
    "self cancelled exchange cannot retry even if it returns a response()",
    "observer exceptions cannot strand a successful write()",
    "malformed or misleading error fields preserve HTTP context()",
    "unreliable provenance is never a completed registration()",
    "completed and queued batches must account for submitted duplicates()",
    "webhook operations and rates require coherent evidence()",
}


def verify_reports(reports):
    for suite, minimum in {
        "Contract": 54,
        "Gateway": 2,
        "Offline": 4,
        "Reliability": 7,
        "Response": len(RESPONSE_CHECKS),
        "Signature": 4,
        "Validation": 3,
    }.items():
        path = reports / f"TEST-com.avatcado.kotlin.{suite}Test.xml"
        if not path.is_file():
            raise RuntimeError(f"Missing test suite {suite}")
        report = ET.parse(path).getroot()
        details = report.attrib
        if suite == "Response" and not RESPONSE_CHECKS.issubset({case.get("name") for case in report.findall("testcase")}):
            raise RuntimeError("Missing Kotlin Response checks")
        if int(details["tests"]) < minimum or any(
            int(details[k]) for k in ("skipped", "errors", "failures")
        ):
            raise RuntimeError(f"Incomplete tests in {suite}")


def verify_abi(baseline, compiled):
    if not baseline.stat().st_size or baseline.read_bytes() != compiled.read_bytes():
        raise RuntimeError("The compiled public API differs from the reviewed baseline")


def verify_artifacts(module):
    (version,) = module.glob("*/*.pom")
    project = ET.parse(version)
    assert project.findtext("{*}groupId") == "com.avatcado"
    assert project.findtext("{*}artifactId") == "avatcado-kotlin"
    assert project.findtext("{*}developers/{*}developer/{*}name") == "Remco de Jongh"
    assert project.findtext("{*}licenses/{*}license/{*}name") == "MIT License"
    assert project.find("{*}repositories") is None
    deps = {
        d.findtext("{*}artifactId")
        for d in project.findall("{*}dependencies/{*}dependency")
    }
    assert deps == {"avatcado-jvm-core", "kotlin-stdlib", "kotlinx-coroutines-core-jvm"}
    prefix = version.stem
    for suffix, member in [
        ("", "com/avatcado/kotlin/Avatcado.class"),
        ("-sources", "com/avatcado/kotlin/Avatcado.kt"),
        ("-javadoc", "index.html"),
    ]:
        with zipfile.ZipFile(version.with_name(prefix + suffix + ".jar")) as jar:
            assert jar.testzip() is None
            assert member in jar.namelist()
            assert "META-INF/LICENSE" in jar.namelist()
            assert not any(
                "gateway/" in name or "fixtures/" in name for name in jar.namelist()
            )
            if not suffix:
                assert int.from_bytes(jar.read(member)[6:8], "big") == 61
        if (
            ROOT / "build/libs" / (prefix + suffix + ".jar")
        ).read_bytes() != version.with_name(prefix + suffix + ".jar").read_bytes():
            raise RuntimeError("Stale Maven output")
    assert prefix == "avatcado-kotlin-" + project.findtext("{*}version")
    assert version.parent.name == project.findtext("{*}version")
    return version


def bundle(descriptor, output):
    output.mkdir(parents=True, exist_ok=True)
    artifact = output / (descriptor.stem + ".zip")
    with zipfile.ZipFile(artifact, "x") as archive:
        for suffix in ("-javadoc.jar", "-sources.jar", ".jar", ".module", ".pom"):
            source = descriptor.with_name(descriptor.stem + suffix)
            assert source.is_file() and not source.is_symlink()
            entry = zipfile.ZipInfo(source.relative_to(REPO).as_posix())
            entry.external_attr = 0o100644 << 16
            archive.writestr(entry, source.read_bytes())
    print(artifact.name, hashlib.sha256(artifact.read_bytes()).hexdigest())


def run():
    if not __debug__:
        raise RuntimeError("Python assertions must be enabled")
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--core", type=Path, help="Local Maven repository containing a core candidate"
    )
    parser.add_argument(
        "--offline", action="store_true", help="Resolve from the existing Gradle cache"
    )
    parser.add_argument(
        "--out", type=Path, help="Archive the verified Maven files in this directory"
    )
    args = parser.parse_args()
    if args.offline and args.core is None:
        parser.error("--offline requires --core with a reviewed local Maven repository")
    with tempfile.TemporaryDirectory(prefix="avatcado-core-") as work:
        source = Path(work) / "verified"
        verify_core.stage(source, args.core)
        check(args, source)


def build_sdk(command, env):
    """Retry a missing Kotlin plugin once in CI, before running any Gradle task."""
    for attempt in range(2):
        result = subprocess.run(
            command, cwd=ROOT, env=env, text=True, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
        )
        print(result.stdout, end="", flush=True)
        if result.returncode == 0:
            return
        retry = (
            attempt == 0
            and result.returncode == 1
            and env.get("CI") == "true"
            and "--offline" not in command
            and "> Task " not in result.stdout
            and "Plugin [id: 'org.jetbrains.kotlin.jvm', version:" in result.stdout
            and "could not resolve plugin artifact 'org.jetbrains.kotlin.jvm:"
                "org.jetbrains.kotlin.jvm.gradle.plugin:" in result.stdout
        )
        if not retry:
            result.check_returncode()
        print("Kotlin plugin resolution failed before any tasks. Retrying once in 30 seconds.")
        time.sleep(30)


def check(args, source):
    gradle = [
        os.environ.get("GRADLE_EXECUTABLE", str(ROOT / "gradlew")),
        "--console=plain",
        "--max-workers=2",
        "-Pkotlin.compiler.execution.strategy=in-process",
    ]
    gradle.extend([
        "-I",
        str(ROOT / "tests/local-core.gradle"),
        "-PlocalCore=" + str(source.resolve(strict=True)),
    ])
    if args.offline:
        gradle.append("--offline")
    env = {k: v for k, v in os.environ.items() if not k.startswith("AVATCADO_")}
    build_sdk([*gradle, "clean", "check", "publishSdkPublicationToVerificationRepository"], env)
    verify_core.verify_gateway(ROOT / "build/gateway/lib")
    verify_reports(ROOT / "build/test-results/test")
    verify_abi(
        ROOT / "api/avatcado-kotlin.api", ROOT / "build/kotlin/abi/avatcado-kotlin.api"
    )
    descriptor = verify_artifacts(MODULE)
    with tempfile.TemporaryDirectory(prefix="kotlin-consumer-") as directory:
        app = Path(directory) / "checkout"
        shutil.copytree(
            ROOT / "examples/checkout",
            app,
            ignore=shutil.ignore_patterns("build", ".gradle", ".kotlin"),
        )
        readme = (ROOT / "README.md").read_text()
        (installation,) = re.findall(
            r"^```kotlin-dsl\n(.*?)^```", readme, re.MULTILINE | re.DOTALL
        )
        build_script = (app / "build.gradle.kts").read_text()
        assert all(line in build_script for line in installation.strip().splitlines())
        snippets = re.findall(
            r"^```kotlin\n(.*?)^```", readme, re.MULTILINE | re.DOTALL
        )
        assert len(snippets) == 3
        fixture = json.loads((ROOT / "tests/fixtures/contract-v1.json").read_text())
        event = next(c["callbacks"][0] for c in fixture["cases"] if c["id"] == "async")
        (app / "event.json").write_text(event["body"])
        (app / "headers.txt").write_text(
            "\n".join(f"{k}={v}" for k, v in event["headers"].items())
        )
        (app / "secret.txt").write_text(fixture["webhook_secret"])
        for index, snippet in enumerate(snippets):
            (app / f"src/main/kotlin/Readme{index}.kt").write_text(
                f"package docs{index}\n" + snippet
            )
        shutil.copy(ROOT / "tests/ReadmeCheck.kt", app / "src/main/kotlin")
        with (app / "build.gradle.kts").open("a") as build:
            build.write(
                '\ntasks.register<JavaExec>("readme") {\n'
                "    classpath = sourceSets.main.get().runtimeClasspath\n"
                '    mainClass.set("ReadmeCheckKt")\n}\n'
            )
        check = [
            *gradle,
            "--quiet",
            "-p",
            str(app),
            "-I",
            str(ROOT / "tests/local-sdk.gradle"),
            "-PlocalSdk=" + str(REPO),
            "run",
            "readme",
        ]
        output = subprocess.run(
            check, cwd=ROOT, env=env, text=True, stdout=subprocess.PIPE, check=True
        ).stdout
        expected = [
            "VERIFIED",
            "NEGATIVE",
            "EDIT_NUMBER",
            "TRY_LATER",
            "README checks passed",
        ]
        if output.strip().splitlines() != expected:
            raise RuntimeError(
                "The installed application did not produce the expected outcomes"
            )
        print(f"Installed and checked {descriptor.stem} in a clean Gradle project")
    verify_core.verify_gateway(ROOT / "build/gateway/lib")
    if args.out:
        bundle(descriptor, args.out)


if __name__ == "__main__":
    run()
