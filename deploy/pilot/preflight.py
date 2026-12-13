"""Fail closed on an unmounted pilot volume or an invalid gateway identity."""
import argparse
import ipaddress
import os
from pathlib import Path
import re
import ssl
import subprocess
import stat
import sys
import tempfile

ROOT = Path("/opt/zhixu-pilot")
RUNTIME = Path("/run/zhixu-public")
POLICY = Path("/etc/zhixu/protected")
DATA = ("data/mysql", "data/storage", "data/api-tmp", "data/processor-tmp",
        "private", "backups")


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def volume_id(device):
    number = f"{os.major(device)}:{os.minor(device)}"
    return (Path("/sys/dev/block") / number / "dm/uuid").read_text().strip()


def storage(root):
    # Strict profile: a single direct LUKS mapping, no nested external volumes.
    device = root.stat().st_dev
    require(re.fullmatch(r"CRYPT-LUKS[12]-[a-fA-F0-9]{32}-.+", volume_id(device)),
            "A directly mounted LUKS volume is required")
    for name in ("", *DATA):
        path = root / name
        require(path.is_dir() and path.resolve(strict=True) == path and path.stat().st_dev == device,
                "Missing, linked or off-volume data directory")


def compose_files(root):
    files = ["-f", "compose.yaml"]
    if (root / "compose.override.yaml").is_file():
        files += ["-f", "compose.override.yaml"]
    return files + ["-f", "compose.protected.yaml"]


def manage(root, action):
    if action == "start":
        require(POLICY.is_file(), "Missing protected profile policy")
        storage(root)
        args = ["up", "-d", "--no-build", "--wait", "--wait-timeout", "120"]
    else:
        args = ["stop"]
    subprocess.run(["/usr/bin/docker", "compose", *compose_files(root), *args],
                   cwd=root, check=True)


def hostname(value):
    host = value.strip().lower()
    try:
        return str(ipaddress.IPv4Address(host))
    except ValueError:
        pass
    labels = host.split(".")
    require(1 < len(labels) and len(host) <= 253 and not labels[-1].isdigit() and
            all(re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", part) for part in labels),
            "Expected one DNS hostname or IPv4 address")
    return host


def handshake(server, client, host):
    # Exercise the actual key pair and certificate chain without opening a listener.
    incoming, outgoing, replies, requests = (ssl.MemoryBIO() for _ in range(4))
    peer = server.wrap_bio(incoming, outgoing, server_side=True)
    browser = client.wrap_bio(replies, requests, server_hostname=host)
    for _ in range(12):
        done = True
        for session, source, target in ((browser, requests, incoming), (peer, outgoing, replies)):
            try:
                session.do_handshake()
            except ssl.SSLWantReadError:
                done = False
            target.write(source.read())
        if done:
            return browser.version()
    raise ValueError("TLS handshake did not complete")


def gateway(directory, runtime):
    host = hostname((directory / "hostname").read_text(encoding="ascii"))
    key = directory / "privkey.pem"
    info = key.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, "Invalid key file")
    if os.name == "posix":
        require(info.st_uid == os.geteuid() and not info.st_mode & 0o077, "Expected owner-only private key")
    server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server.minimum_version = ssl.TLSVersion.TLSv1_2
    server.set_ciphers("ECDHE+AESGCM:ECDHE+CHACHA20")
    server.load_cert_chain(directory / "fullchain.pem", key, password=b"")
    ca = directory / "ca.pem"
    client = ssl.create_default_context(cafile=ca if ca.exists() else None)
    for version in (ssl.TLSVersion.TLSv1_2, ssl.TLSVersion.TLSv1_3):
        client.maximum_version = version
        client.minimum_version = version
        handshake(server, client, host)
    # Accept only the configured authority, never redirect to a caller-provided host.
    pattern = host.replace(".", "[.]")
    text = 'if ($http_host !~* "^' + pattern + '(:18443)?$") { return 421; }\n'
    with tempfile.NamedTemporaryFile(dir=runtime, mode="w", delete=False) as output:
        output.write(text)
    os.replace(output.name, runtime / "site.conf")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["gateway", "storage", "start", "stop"])
    mode = parser.parse_args().mode
    try:
        if mode == "storage":
            storage(ROOT)
        elif mode == "gateway":
            gateway(ROOT / "private/tls", RUNTIME)
        else:
            manage(ROOT, mode)
    except (ValueError, OSError, ssl.SSLError):
        sys.exit(f"Zhixu {mode} preflight failed. Check protected paths and configuration.")
