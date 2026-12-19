"""Verify the bootstrap classpath before Maven loads any project or plugin."""

import argparse
from contextlib import closing
import hashlib
import http.client
from pathlib import Path
import re
import tempfile
import time

import ci_inputs

INVENTORY = Path(__file__).with_name("maven-inputs.sha256")
ARCHIVE = "maven-inputs.zip"
LIMIT = 16 * ci_inputs.MIB
TIMEOUT = 30
BUDGET = 8 * 60
DELAY = 0.65


def require(value):
    if not value:
        raise RuntimeError("Unexpected JVM bootstrap inputs")


def pins():
    entries = {}
    for line in INVENTORY.read_text(encoding="ascii").splitlines():
        checksum, _, name = line.partition("  ")
        require(re.fullmatch("[0-9a-f]{64}", checksum) and name not in entries)
        if name != ARCHIVE:
            parts = name.split("/")
            require(len(parts) >= 4 and not name.startswith("com/avatcado/"))
            require(all(re.fullmatch("[A-Za-z0-9][A-Za-z0-9._+-]{0,211}", part) for part in parts))
            module, version, file = parts[-3:]
            require(file.startswith(module + "-" + version) and file.endswith((".jar", ".pom")))
        entries[name] = checksum
    require(ARCHIVE in entries and 1 < len(entries) <= 512)
    checksum = entries.pop(ARCHIVE)
    return checksum, entries


def download(client, name):
    try:
        client.request("GET", "/maven2/" + name, headers={"User-Agent": "Avatcado-Kotlin-CI/1.0"})
        response = client.getresponse()
        if response.status == 429:
            raise RuntimeError("Maven Central rate limited the bootstrap. Wait before a new run.")
        require(response.status == 200)
        size = response.getheader("Content-Length")
        if size is not None:
            require(re.fullmatch("[0-9]{1,8}", size) and 0 < int(size) <= LIMIT)
        data = response.read(LIMIT + 1)
        require(0 < len(data) <= LIMIT and (size is None or int(size) == len(data)))
        return data
    except (OSError, ValueError, http.client.HTTPException):
        raise RuntimeError("Could not retrieve a pinned Maven bootstrap file") from None


def stage(archive, output, hit):
    checksum, expected = pins()
    require(not output.exists() and not output.is_symlink())
    require(archive.name == ARCHIVE and not archive.is_symlink() and not archive.parent.is_symlink())
    if hit == "":
        require(not archive.parent.exists())
        archive.parent.mkdir()
        with tempfile.TemporaryDirectory() as work:
            downloaded = {}
            deadline = time.monotonic() + BUDGET
            with closing(http.client.HTTPSConnection("repo.maven.apache.org", timeout=TIMEOUT)) as client:
                for name, pin in expected.items():
                    if downloaded:
                        time.sleep(DELAY)
                    if time.monotonic() + TIMEOUT > deadline:
                        raise RuntimeError("Maven bootstrap exceeded its time budget")
                    data = download(client, name)
                    require(hashlib.sha256(data).hexdigest() == pin)
                    path = Path(work) / name
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_bytes(data)
                    downloaded[name] = path
            require(ci_inputs.write(downloaded, archive) == checksum)
    else:
        require(hit == "true" and archive.is_file())
    require(list(archive.parent.iterdir()) == [archive])
    with tempfile.TemporaryDirectory(dir=output.parent) as work:
        prepared = Path(work) / "checked"
        ci_inputs.unpack(archive, prepared, checksum, lambda names: require(set(names) == expected.keys()))
        for name, pin in expected.items():
            with (prepared / name).open("rb") as source:
                require(ci_inputs.digest(source) == pin)
        prepared.rename(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("hit", choices=("", "true"))
    args = parser.parse_args()
    stage(args.archive, args.output, args.hit)
