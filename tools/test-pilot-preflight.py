"""Local synthetic TLS handshakes and simulated encrypted-volume checks."""
import datetime as dt
from pathlib import Path
import ssl
import sys
import tempfile
import unittest
from unittest.mock import patch

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy/pilot"))
import preflight as gate

UUID = "CRYPT-LUKS2-" + "a" * 32 + "-pilot"


class TestPilot(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        for name in gate.DATA:
            (self.root / name).mkdir(parents=True)
        (self.root / "hostname").write_text("kb.example.test")
        self.issue()

    def issue(self, expired=False):
        key = ec.generate_private_key(ec.SECP256R1())
        name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "kb.example.test")])
        now = dt.datetime.now(dt.timezone.utc)
        cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now - dt.timedelta(days=2))
                .not_valid_after(now + dt.timedelta(days=-1 if expired else 1))
                .add_extension(x509.SubjectAlternativeName([x509.DNSName("kb.example.test")]), False)
                .sign(key, hashes.SHA256()))
        for path in ("fullchain.pem", "ca.pem"):
            (self.root / path).write_bytes(cert.public_bytes(serialization.Encoding.PEM))
        private = self.root / "privkey.pem"
        private.write_bytes(key.private_bytes(serialization.Encoding.PEM,
                            serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
        private.chmod(0o600)

    def test_tls_protocols(self):
        with patch.object(gate, "handshake", wraps=gate.handshake) as handshake:
            gate.gateway(self.root, self.root)
            self.assertEqual(handshake.call_count, 2)
        self.assertIn("kb[.]example[.]test", (self.root / "site.conf").read_text())

    def test_expired(self):
        self.issue(True)
        with self.assertRaises(ssl.SSLCertVerificationError):
            gate.gateway(self.root, self.root)

    def test_untrusted(self):
        old = (self.root / "ca.pem").read_bytes()
        self.issue()
        (self.root / "ca.pem").write_bytes(old)
        with self.assertRaises(ssl.SSLCertVerificationError):
            gate.gateway(self.root, self.root)

    def test_mismatched_key(self):
        old = (self.root / "privkey.pem").read_bytes()
        self.issue()
        (self.root / "privkey.pem").write_bytes(old)
        with self.assertRaises(ssl.SSLError):
            gate.gateway(self.root, self.root)

    def test_invalid_identity_preserves_config(self):
        gate.gateway(self.root, self.root)
        old = (self.root / "site.conf").read_bytes()
        for value in ("other.example.test", "kb.example.test;return 200", "bad:443", "a\n.test"):
            (self.root / "hostname").write_text(value)
            with self.assertRaises((ValueError, ssl.SSLError)):
                gate.gateway(self.root, self.root)
            self.assertEqual(old, (self.root / "site.conf").read_bytes())

    def test_missing_mount(self):
        with patch.object(gate, "volume_id", return_value="LVM-plain"), self.assertRaises(ValueError):
            gate.storage(self.root)

    def test_missing_storage(self):
        with patch.object(gate, "volume_id", return_value=UUID):
            gate.storage(self.root)
            (self.root / "data/storage").rmdir()
            with self.assertRaises(ValueError):
                gate.storage(self.root)

    def test_guard_before_compose(self):
        with (patch.object(gate, "POLICY", self.root / "hostname"),
              patch.object(gate, "volume_id", return_value="") as volume,
              patch.object(gate.subprocess, "run") as run):
            with self.assertRaises(ValueError):
                gate.manage(self.root, "start")
            run.assert_not_called()
            volume.return_value = UUID
            (self.root / "compose.override.yaml").touch()
            gate.manage(self.root, "start")
            command = run.call_args.args[0]
            self.assertLess(command.index("compose.override.yaml"), command.index("compose.protected.yaml"))


if __name__ == "__main__":
    unittest.main()
