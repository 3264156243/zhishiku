"""Run with python tools/test-snapshot-vault.py. Synthetic files only."""
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from types import SimpleNamespace

PILOT = Path(__file__).resolve().parents[1] / "deploy/pilot"
sys.path.insert(0, str(PILOT))
import snapshot
import snapshot_vault as vault


class ArchiveTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.source = self.root / "plain"
        name = "a" * 32
        body = b"confidential-original" * 60000
        (self.root / name).write_bytes(body)
        self.manifest = snapshot.capture(
            self.source, self.root, f"{name}\t{hashlib.sha256(body).hexdigest()}\t{len(body)}",
            "1\t1\t1\t0\t0\t0\t93", lambda out: out.write(b"private-database"))
        self.archive = self.root / "first.zxb"
        self.key = self.root / "K1"
        self.second = self.root / "K2"
        vault.generate(self.key)
        vault.generate(self.second)
        self.secret = vault.key_bytes(self.key)
        vault.seal(self.source, self.archive, "K1", self.secret)

    def cli(self, *args, ok=True):
        result = subprocess.run([sys.executable, str(PILOT / "snapshot_vault.py"), *args,
                                 "--key", self.key, "--version", "K1"], capture_output=True)
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        self.assertNotIn(self.secret, result.stdout + result.stderr)

    def test_multiblock_restore(self):
        data = self.archive.read_bytes()
        for marker in (b"private-database", b"confidential-original", b"zhixu_pilot", b"a" * 32):
            self.assertNotIn(marker, data)
        self.cli("verify", self.archive)
        self.cli("restore", self.archive, self.root / "restored")
        self.assertEqual(snapshot.verify(self.root / "restored"), self.manifest)

    def test_immutable_rotation(self):
        new = self.root / "new.zxb"
        self.cli("rotate", self.archive, new, "--new-version", "K2", "--new-key", self.second)
        self.assertEqual(vault.unpack(new, "K2", vault.key_bytes(self.second)), self.manifest)
        self.cli("verify", self.archive)
        self.cli("verify", new, ok=False)
        with self.assertRaises(ValueError):
            vault.unpack(new, "K2", self.secret)

    def test_truncate_append_modify(self):
        data = self.archive.read_bytes()
        for broken in (data[:-1], data + b"x", data[:100] + bytes([data[100] ^ 1]) + data[101:]):
            self.archive.write_bytes(broken)
            self.cli("restore", self.archive, self.root / "output", ok=False)
            self.assertFalse((self.root / "output").exists())
            self.assertFalse(list(self.root.glob(".restore-*")))

    def test_no_overwrite(self):
        self.cli("restore", self.archive, self.source, ok=False)
        self.cli("seal", self.source, self.archive, ok=False)
        self.cli("verify", self.archive)
        with self.assertRaises(FileExistsError):
            vault.generate(self.key)

    def test_invalid_key(self):
        self.key.write_bytes(b"short")
        self.cli("verify", self.archive, ok=False)

    def test_corrupt_source(self):
        (self.source / "database.sql").write_bytes(b"changed")
        self.cli("seal", self.source, self.root / "bad.zxb", ok=False)
        self.assertFalse((self.root / "bad.zxb").exists())

    def test_protected_mode(self):
        import os
        result = subprocess.run([sys.executable, str(PILOT / "snapshot.py"), "verify", self.source],
                                env={**os.environ, "ZHIXU_REQUIRE_ENCRYPTED_BACKUPS": "1"},
                                capture_output=True)
        self.assertIn(b"Encrypted backups required", result.stderr)
        self.assertNotEqual(result.returncode, 0)

    def maintenance(self, failure):
        backups = self.root / "backups"
        backups.mkdir()
        actions = []

        def compose(*args, **kwargs):
            actions.append(args[0])
            active = args[-1] == "db" or "stop" not in actions
            return SimpleNamespace(stdout=b"container" if active else b"")

        def capture(target, *args):
            import shutil
            shutil.copytree(self.source, target)
            if failure:
                (target / "database.sql").write_bytes(b"corrupt")
            return self.manifest

        with (patch.object(snapshot, "PILOT", self.root),
              patch.object(snapshot, "compose", side_effect=compose),
              patch.object(snapshot, "run", return_value=SimpleNamespace(stdout=b"zhixu-pilot")),
              patch.object(snapshot, "query", return_value=""),
              patch.object(snapshot, "capture", side_effect=capture)):
            if failure:
                with self.assertRaises(RuntimeError):
                    snapshot.create(("K1", self.secret))
            else:
                snapshot.create(("K1", self.secret))
        self.assertIn("stop", actions)
        self.assertEqual(actions[-1], "up")
        files = list(backups.iterdir())
        self.assertEqual(len(files), 0 if failure else 1)
        if not failure:
            self.assertEqual(files[0].suffix, ".zxb")
            self.assertEqual(vault.unpack(files[0], "K1", self.secret), self.manifest)

    def test_maintenance_publish(self):
        self.maintenance(False)

    def test_maintenance_failure(self):
        self.maintenance(True)


if __name__ == "__main__":
    unittest.main()
