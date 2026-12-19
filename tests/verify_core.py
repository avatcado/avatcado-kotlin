"""Verify the independently reviewed JVM core before it enters the build."""

import argparse
import hashlib
import http.client
import re
from pathlib import Path

PIN_FILE = Path(__file__).resolve().parents[1] / "tests/core.sha256"
BINARY = "com/avatcado/avatcado-jvm-core/0.1.0/avatcado-jvm-core-0.1.0.jar"
FILES = (
    "com/avatcado/avatcado-parent/0.1.0/avatcado-parent-0.1.0.pom",
    BINARY.removesuffix(".jar") + ".pom",
    BINARY,
)
LIMIT = 2 * 1024 * 1024


def pins():
    entries = PIN_FILE.read_text(encoding="ascii").splitlines()
    result = {}
    for entry in entries:
        digest, _, name = entry.partition("  ")
        if name not in FILES or name in result or not re.fullmatch("[0-9a-f]{64}", digest):
            raise RuntimeError("Unexpected JVM core checksum record")
        result[name] = digest
    if set(result) != set(FILES):
        raise RuntimeError("Incomplete JVM core checksums")
    return result


def _request(host, path, status):
    # Direct TLS connections carry no credentials or user-provided headers.
    client = http.client.HTTPSConnection(host, timeout=30)
    try:
        client.request("GET", path)
        response = client.getresponse()
        if response.status != status:
            raise RuntimeError("Unexpected response from the JVM core repository")
        if status != 200:
            return response.getheader("Location")
        length = response.getheader("Content-Length")
        if length is not None and (not re.fullmatch(r"[0-9]{1,8}", length) or int(length) > LIMIT):
            raise RuntimeError("Invalid core file length")
        data = response.read(LIMIT + 1)
        if not data or len(data) > LIMIT or (length is not None and len(data) != int(length)):
            raise RuntimeError("Invalid core file length")
        return data
    except (OSError, ValueError, http.client.HTTPException):
        # A redirect can include a temporary signed query. Never print it.
        raise RuntimeError("JVM core download failed") from None
    finally:
        client.close()


def download(relative):
    if relative not in FILES:
        raise RuntimeError("Unrecognized JVM core artifact")
    asset = "/avatcado/avatcado-java/releases/download/v0.1.0/" + Path(relative).name
    first = _request("www.avatcado.com", "/maven/" + relative, 307)
    if first != "https://github.com" + asset:
        raise RuntimeError("Unexpected JVM core release URL")
    second = _request("github.com", asset, 302)
    # Accept only this repository's release asset on GitHub's dedicated host.
    match = re.fullmatch(
        r"https://release-assets\.githubusercontent\.com"
        r"(/github-production-release-asset/1503244227/"
        r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\?[A-Za-z0-9+.%_=;&~:/,-]{1,8192})",
        second or "",
    )
    if not match:
        raise RuntimeError("Unexpected JVM core asset URL")
    return _request("release-assets.githubusercontent.com", match.group(1), 200)


def local(file):
    if file.is_symlink() or not file.is_file() or file.stat().st_size > LIMIT:
        raise RuntimeError("Missing or invalid JVM core artifact")
    return file.read_bytes()


def check(data, expected):
    if len(data) > LIMIT or hashlib.sha256(data).hexdigest() != expected:
        raise RuntimeError("JVM core differs from its reviewed SHA-256 pin")


def verified_files(source):
    files = {}
    for relative, expected in pins().items():
        data = local(source / relative) if source is not None else download(relative)
        check(data, expected)
        files[relative] = data
    return files


def verify_repository(source):
    verified_files(source)


def stage(output, source=None):
    if output.exists() or output.is_symlink():
        raise RuntimeError("Choose a new JVM core output directory")
    files = verified_files(source)
    output.mkdir(parents=True)
    for name, data in files.items():
        dest = output / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)
    verify_repository(output)


def verify_binary(file):
    check(local(file), pins()[BINARY])


def verify_gateway(folder):
    expected = folder / Path(BINARY).name
    if list(folder.glob("avatcado-jvm-core-*.jar")) != [expected]:
        raise RuntimeError("Unexpected JVM core in gateway")
    verify_binary(expected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--source", type=Path, help="Local Maven repository to stage")
    mode.add_argument("--avatcado", "--central", action="store_true", help="Stage from the Avatcado Maven repository")
    mode.add_argument("--repository", type=Path, help="Verify an existing repository")
    mode.add_argument("--binary", type=Path, help="Verify the copied gateway binary")
    parser.add_argument("--out", type=Path, help="New directory for staging")
    args = parser.parse_args()
    if args.avatcado or args.source is not None:
        if args.out is None:
            parser.error("Staging requires --out")
        stage(args.out, args.source)
    elif args.out is not None:
        parser.error("--out is only valid for staging")
    elif args.binary is not None:
        verify_binary(args.binary)
    else:
        verify_repository(args.repository)
