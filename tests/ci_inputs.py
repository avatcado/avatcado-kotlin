"""Transfer only the current run's Gradle dependency inputs to the offline matrix."""

import argparse
import hashlib
import re
import shutil
import stat
from pathlib import Path
from zipfile import ZIP_STORED, ZipFile, ZipInfo

MIB = 1024 * 1024
MAX_BYTES = 480 * MIB
MAX_ENTRY = 128 * MIB
MAX_COUNT = 12_000
# Gradle 9.3.1. Review the layout when the wrapper changes.
METADATA = "metadata-2.107"
INDEX = {
    "module-artifact.bin",
    "module-artifacts.bin",
    "module-metadata.bin",
    "module-versions.bin",
    "resource-at-url.bin",
}


def require(condition):
    if not condition:
        raise RuntimeError("Invalid CI dependency inputs")


def digest(stream):
    result = hashlib.sha256()
    for block in iter(lambda: stream.read(MIB), b""):
        result.update(block)
    return result.hexdigest()


def validate(names):
    require(METADATA + "/module-metadata.bin" in names)
    jars = False
    for name in names:
        parts = name.split("/")
        require(all(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._+-]{0,211}", part) for part in parts))
        if len(parts) == 2 and parts[0] == METADATA and parts[1] in INDEX:
            continue
        if len(parts) == 7 and parts[:2] == [METADATA, "descriptors"]:
            require(parts[-1] == "descriptor.bin" and re.fullmatch("[0-9a-f]{32}", parts[-2]))
            group = parts[2]
        else:
            require(len(parts) == 6 and parts[0] == "files-2.1")
            _, group, module, version, key, file = parts
            require(re.fullmatch("[0-9a-f]{1,40}", key))
            require(file.startswith(module + "-" + version) and file.endswith((".jar", ".pom", ".module")))
            jars |= file.endswith(".jar")
        require(group != "com.avatcado" and not group.startswith("com.avatcado."))
    require(jars)


def inputs(root):
    require(not root.is_symlink() and root.is_dir())
    for item in sorted(root.iterdir()):
        require(not item.is_symlink())
        if item.is_dir():
            yield from inputs(item)
        else:
            require(item.is_file() and item.stat().st_nlink == 1)
            yield item


def write(files, archive):
    require(0 < len(files) <= MAX_COUNT)
    total = 0
    with ZipFile(archive, "x", compression=ZIP_STORED) as out:
        for name, file in sorted(files.items()):
            info = ZipInfo(name)
            info.external_attr = (stat.S_IFREG | 0o644) << 16
            size = file.stat().st_size
            total += size
            require(0 < size <= MAX_ENTRY and total <= MAX_BYTES)
            with file.open("rb") as source, out.open(info, "w") as target:
                shutil.copyfileobj(source, target, MIB)
    with archive.open("rb") as source:
        return digest(source)


def unpack(archive, output, expected, check):
    require(re.fullmatch("[0-9a-f]{64}", expected))
    require(not archive.is_symlink() and archive.is_file())
    require(archive.stat().st_nlink == 1 and archive.stat().st_size <= MAX_BYTES + 16 * MIB)
    require(not output.exists() and not output.is_symlink())
    with archive.open("rb") as source:
        require(digest(source) == expected)
        source.seek(0)
        with ZipFile(source) as bundle:
            entries = bundle.infolist()
            names = [e.filename for e in entries]
            require(0 < len(entries) <= MAX_COUNT and len(set(names)) == len(entries))
            require(sum(e.file_size for e in entries) <= MAX_BYTES)
            for e in entries:
                require(e.filename == e.orig_filename and stat.S_ISREG(e.external_attr >> 16))
                require(e.compress_type == ZIP_STORED and 0 < e.file_size <= MAX_ENTRY)
                require(e.compress_size == e.file_size and not e.flag_bits and not e.extra)
            check(names)
            output.mkdir(parents=True)
            for e in entries:
                file = output / e.filename
                file.parent.mkdir(parents=True, exist_ok=True)
                with bundle.open(e) as src, file.open("xb") as dest:
                    shutil.copyfileobj(src, dest, MIB)
                file.chmod(0o444)


def prepare(root, archive):
    files = {f.relative_to(root).as_posix(): f for f in inputs(root)}
    files.pop("gc.properties", None)
    files.pop("modules-2.lock", None)
    validate(files)
    return write(files, archive)


def restore(archive, cache, expected):
    require(not cache.exists() and not cache.is_symlink())
    unpack(archive, cache / "modules-2", expected, validate)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="action", required=True)
    pack = modes.add_parser("prepare")
    pack.add_argument("modules", type=Path)
    pack.add_argument("archive", type=Path)
    read = modes.add_parser("restore")
    read.add_argument("archive", type=Path)
    read.add_argument("cache", type=Path)
    read.add_argument("expected")
    args = parser.parse_args()
    if args.action == "prepare":
        print(prepare(args.modules, args.archive))
    else:
        restore(args.archive, args.cache, args.expected)
