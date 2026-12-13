"""Authenticated, versioned pilot snapshot archives. Keys live outside the archive."""
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import stat
import tempfile

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

MAGIC = b"ZHIXU-BACKUP-1\0"
BLOCK = 1024 * 1024
VERSION = re.compile(r"[A-Za-z0-9_-]{1,32}")


def require(ok):
    if not ok:
        raise ValueError("Invalid snapshot archive, key version or file permissions.")


def key_bytes(path):
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_size == 32 and info.st_nlink == 1)
    if os.name == "posix":
        require(info.st_uid == os.geteuid() and not info.st_mode & 0o077)
    key = path.read_bytes()
    require(len(key) == 32)
    return key


def generate(path):
    with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "wb") as out:
        out.write(secrets.token_bytes(32))


def cipher(header, version, key):
    require(VERSION.fullmatch(version) and header.startswith(MAGIC))
    require(header[len(MAGIC):-32] == version.encode().ljust(32, b"\0"))
    derived = HKDF(algorithm=hashes.SHA256(), length=32, salt=header[-32:],
                   info=MAGIC).derive(key)
    return AESGCM(derived)


def frames(stream, aes, header, writing):
    sequence = 0

    def frame(data=None):
        nonlocal sequence
        nonce = sequence.to_bytes(12, "big")
        sequence += 1
        if writing:
            require(len(data) <= BLOCK)
            encrypted = aes.encrypt(nonce, data, header)
            stream.write(len(encrypted).to_bytes(4, "big") + encrypted)
            return
        size = int.from_bytes(stream.read(4), "big")
        require(16 <= size <= BLOCK + 16)
        try:
            return aes.decrypt(nonce, stream.read(size), header)
        except InvalidTag:
            raise ValueError("Snapshot authentication failed.") from None
    return frame


def entries(manifest):
    require(manifest["format"] == 1 and manifest["schema"] == "zhixu_pilot")
    yield "database.sql", manifest["databaseSha256"], None
    for name, item in sorted(manifest["objects"].items()):
        require(re.fullmatch("[a-f0-9]{32}", name))
        yield "objects/" + name, item["sha256"], item["bytes"]


def seal(source, destination, version, key):
    import snapshot
    manifest = snapshot.verify(source)
    header = MAGIC + version.encode().ljust(32, b"\0") + secrets.token_bytes(32)
    aes = cipher(header, version, key)
    require(not destination.resolve().is_relative_to(source.resolve()))
    with tempfile.TemporaryDirectory(dir=destination.parent) as work:
        temp = Path(work) / "archive"
        with temp.open("xb") as out:
            if os.name == "posix":
                os.fchmod(out.fileno(), 0o600)
            out.write(header)
            write = frames(out, aes, header, True)
            raw = json.dumps(manifest, separators=(",", ":")).encode()
            for start in range(0, len(raw), BLOCK):
                write(raw[start:start + BLOCK])
            write(b"")
            for name, _, _ in entries(manifest):
                with snapshot.checked_file(source / name).open("rb") as src:
                    while chunk := src.read(BLOCK):
                        write(chunk)
                write(b"")
            out.flush()
            os.fsync(out.fileno())
        unpack(temp, version, key)
        os.link(temp, destination)  # Atomic publication, never overwrite an existing archive.


def unpack(archive, version, key, target=None):
    import snapshot
    with snapshot.checked_file(archive).open("rb") as src:
        header = src.read(len(MAGIC) + 64)
        require(len(header) == len(MAGIC) + 64)
        read = frames(src, cipher(header, version, key), header, False)
        raw = bytearray()
        while chunk := read():
            raw.extend(chunk)
        manifest = json.loads(raw)
        if target is not None:
            (target / "objects").mkdir(mode=0o700)
        for name, expected, size in entries(manifest):
            digest = hashlib.sha256()
            total = 0
            out = (target / name).open("xb") if target is not None else None
            try:
                while chunk := read():
                    digest.update(chunk)
                    total += len(chunk)
                    if out:
                        out.write(chunk)
            finally:
                if out:
                    out.close()
            require(digest.hexdigest() == expected and (total == size if size is not None else total > 0))
        require(not src.read(1))
        if target is not None:
            (target / "manifest.json").write_bytes(raw)
            snapshot.verify(target)
        return manifest


@contextmanager
def restored(archive, version, key, parent):
    with tempfile.TemporaryDirectory(dir=parent, prefix=".restore-") as work:
        folder = Path(work) / "snapshot"
        folder.mkdir(mode=0o700)
        unpack(archive, version, key, folder)
        yield folder


def main():
    import argparse
    import sys

    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("generate").add_argument("key", type=Path)
    for action in ("seal", "verify", "restore", "rotate"):
        command = commands.add_parser(action)
        command.add_argument("source", type=Path)
        command.add_argument("--version", required=True)
        command.add_argument("--key", required=True, type=Path)
        if action != "verify":
            command.add_argument("destination", type=Path)
        if action == "rotate":
            command.add_argument("--new-version", required=True)
            command.add_argument("--new-key", required=True, type=Path)
    args = parser.parse_args()
    try:
        if args.action == "generate":
            generate(args.key)
            return
        key = key_bytes(args.key)
        if args.action == "seal":
            require(not args.key.resolve().is_relative_to(args.source.resolve()))
            seal(args.source, args.destination, args.version, key)
        elif args.action == "verify":
            unpack(args.source, args.version, key)
        else:
            require(not args.destination.exists() and not args.destination.is_symlink())
            with restored(args.source, args.version, key, args.destination.parent) as folder:
                if args.action == "restore":
                    folder.rename(args.destination)
                else:
                    replacement = key_bytes(args.new_key)
                    require(args.version != args.new_version and replacement != key)
                    seal(folder, args.destination, args.new_version, replacement)
        print("Snapshot operation completed and verified.")
    except (OSError, RuntimeError, ValueError, KeyError, TypeError):
        sys.exit("Snapshot operation rejected. Check permissions, key version and archive integrity.")


if __name__ == "__main__":
    main()
