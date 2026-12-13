"""Back up the private cloud pilot and verify recovery in an isolated MySQL container."""
import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time

PILOT = Path("/opt/zhixu-pilot")
SCHEMA = "zhixu_pilot"
KEY = re.compile(r"[a-f0-9]{32}")
SHA = re.compile(r"[a-f0-9]{64}")
REFERENCES = """
SELECT object_key, LOWER(sha256), byte_size FROM knowledge_document WHERE object_key IS NOT NULL
UNION ALL
SELECT object_key, LOWER(sha256), byte_size FROM document_revision WHERE object_key IS NOT NULL
UNION ALL
SELECT object_key, LOWER(sha256), byte_size FROM upload_chunk
UNION ALL
SELECT source_object_key, '', -1 FROM document_task
WHERE source_object_key IS NOT NULL AND state IN ('QUEUED','RUNNING','RETRY_WAIT')
ORDER BY 1, 2, 3;
"""
COUNTS = """SELECT (SELECT COUNT(*) FROM app_user), (SELECT COUNT(*) FROM knowledge_library),
(SELECT COUNT(*) FROM knowledge_document), (SELECT COUNT(*) FROM document_revision),
(SELECT COUNT(*) FROM upload_chunk), (SELECT COUNT(*) FROM document_task),
(SELECT MAX(installed_rank) FROM flyway_schema_history WHERE success=1);"""
MIB = 1024 * 1024


def run(args, *, data=None, output=None, source=None, timeout=120, check=True):
    process = subprocess.run(
        args, cwd=PILOT, input=data, stdin=source, stdout=output or subprocess.PIPE,
        stderr=subprocess.DEVNULL, timeout=timeout, check=False,
    )
    if check and process.returncode:
        raise RuntimeError(f"{' '.join(args[:3])} failed, exit {process.returncode}.")
    return process


def compose(*args, **kwargs):
    return run(["docker", "compose", "--project-name", "zhixu-pilot", *PROFILE, *args], **kwargs)


PROFILE = []


def mysql(container, secret, tool, *options, file_limit=None, **kwargs):
    # The password lives in a read-only file inside the container.
    command = 'export MYSQL_PWD="$(cat "$1")"; shift; exec "$@"'
    args = ["docker", "exec", "-i", container, "sh", "-eu", "-c", command, "mysql",
            secret, tool, "-uroot", *options]
    if file_limit is not None:
        if file_limit <= 0:
            raise RuntimeError("Not enough disk space for the database dump.")
        args = ["prlimit", f"--fsize={file_limit}:{file_limit}", "--", *args]
    return run(args, **kwargs)


def query(container, secret, statement):
    return mysql(container, secret, "mysql", "--batch", "--raw", "--skip-column-names",
                 SCHEMA, data=statement.encode()).stdout.decode().strip()


def references(rows):
    expected = {}
    for line in rows.splitlines():
        key, checksum, size = line.split("\t")
        size = int(size)
        if not KEY.fullmatch(key) or (checksum and not SHA.fullmatch(checksum)):
            raise RuntimeError("A database object reference has an invalid identifier or checksum.")
        if (checksum and size < 0) or (not checksum and size != -1):
            raise RuntimeError("A database object reference has an invalid size.")
        old = expected.get(key)
        if old and old[0] and checksum and old != (checksum, size):
            raise RuntimeError("Database references disagree about an original.")
        if old is None or checksum:
            expected[key] = (checksum, size)
    return expected


def digest(file):
    sha = hashlib.sha256()
    with file.open("rb") as stream:
        for chunk in iter(lambda: stream.read(MIB), b""):
            sha.update(chunk)
    return sha.hexdigest()


def checked_file(file):
    if file.is_symlink() or not file.is_file():
        raise RuntimeError("A snapshot or source file is missing or is not a regular file.")
    return file


def expect_directory(folder):
    if folder.is_symlink() or not folder.is_dir():
        raise RuntimeError("A directory is missing or is a symbolic link.")
    return folder


def verify(path):
    expect_directory(path)
    manifest = json.loads(checked_file(path / "manifest.json").read_text(encoding="utf-8"))
    if manifest["format"] != 1 or manifest["schema"] != SCHEMA:
        raise RuntimeError("Snapshot format or database does not match the pilot.")
    if digest(checked_file(path / "database.sql")) != manifest["databaseSha256"]:
        raise RuntimeError("Database snapshot checksum mismatch.")
    objects = expect_directory(path / "objects")
    actual_keys = {item.name for item in objects.iterdir()}
    if actual_keys != set(manifest["objects"]):
        raise RuntimeError("Snapshot files differ from the manifest.")
    for key, item in manifest["objects"].items():
        if not KEY.fullmatch(key):
            raise RuntimeError("Invalid original identifier in the snapshot.")
        source = checked_file(objects / key)
        if source.stat().st_size != item["bytes"] or digest(source) != item["sha256"]:
            raise RuntimeError("An original file failed verification.")
    return manifest


def capture(path, storage, rows, counts, dump):
    """Write into a private incomplete directory. Publish only after verification."""
    expect_directory(storage)
    path.mkdir(mode=0o700)
    objects = path / "objects"
    objects.mkdir(mode=0o700)
    manifest = {"format": 1, "schema": SCHEMA, "rowCounts": counts.split("\t"), "objects": {}}
    expected = references(rows)
    minimum_free = 768 * MIB
    for key, (checksum, size) in expected.items():
        source = checked_file(storage / key)
        target = objects / key
        if shutil.disk_usage(path).free - source.stat().st_size < minimum_free:
            raise RuntimeError("Not enough disk space for the snapshot.")
        shutil.copyfile(source, target)
        item = {"bytes": target.stat().st_size, "sha256": digest(target)}
        if checksum and (item["bytes"] != size or item["sha256"] != checksum):
            raise RuntimeError("An original does not match its database reference.")
        manifest["objects"][key] = item
    database = path / "database.sql"
    with database.open("xb") as output:
        dump(output)
    if not database.stat().st_size or shutil.disk_usage(path).free < minimum_free:
        raise RuntimeError("Database snapshot was empty or disk reserve is too small.")
    manifest["databaseSha256"] = digest(database)
    (path / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return verify(path)


@contextmanager
def project_lock():
    import fcntl
    expect_directory(PILOT)
    if PILOT.resolve() != PILOT or not (PILOT / "compose.yaml").is_file():
        raise RuntimeError("Expected the dedicated pilot deployment directory.")
    with (PILOT / ".snapshot.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


def create(protection=None):
    container = compose("ps", "-q", "db").stdout.decode().strip()
    api = compose("ps", "-q", "api").stdout.decode().strip()
    if not container or not api:
        raise RuntimeError("The pilot database and API must be running before maintenance.")
    label = run(["docker", "inspect", "-f", '{{index .Config.Labels "com.docker.compose.project"}}',
                 container]).stdout.decode().strip()
    if label != "zhixu-pilot":
        raise RuntimeError("Refusing to back up a database outside the pilot project.")
    backups = expect_directory(PILOT / "backups")
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    final = backups / stamp
    partial = backups / (".incomplete-" + stamp)
    secret = "/run/secrets/mysql-root"

    def dump(output):
        budget = shutil.disk_usage(backups).free - 768 * MIB
        mysql(container, secret, "mysqldump", "--single-transaction", "--skip-lock-tables",
              "--skip-add-locks", "--no-tablespaces", "--set-gtid-purged=OFF", "--skip-triggers",
              "--hex-blob", "--default-character-set=utf8mb4", SCHEMA,
              file_limit=budget, output=output, timeout=300)

    if shutil.disk_usage(backups).free < 1024 * MIB:
        raise RuntimeError("Keep at least 1 GiB free before creating a pilot snapshot.")
    in_maintenance = False
    try:
        in_maintenance = True
        compose("stop", "-t", "30", "api", timeout=45)
        if compose("ps", "-q", "api").stdout.strip():
            raise RuntimeError("The API is still active. A consistent snapshot requires it to stop.")
        manifest = capture(partial, PILOT / "data/storage", query(container, secret, REFERENCES),
                           query(container, secret, COUNTS), dump)
        if protection:
            import snapshot_vault
            version, key = protection
            final = backups / (stamp + "-" + version + ".zxb")
            snapshot_vault.seal(partial, final, version, key)
            shutil.rmtree(partial)
        else:
            partial.rename(final)
        print(f"{final} verified, {len(manifest['objects'])} original objects.", flush=True)
    except BaseException:
        if partial.is_dir() and not partial.is_symlink():
            shutil.rmtree(partial)
        raise
    finally:
        if in_maintenance:
            compose("up", "-d", "--no-build", "--no-deps", "--wait", "--wait-timeout", "85",
                    "api", timeout=100)


def drill(snapshot):
    manifest = verify(snapshot)
    live_db = compose("ps", "-q", "db").stdout.decode().strip()
    if not live_db:
        raise RuntimeError("Cannot identify the pilot database image.")
    image = run(["docker", "inspect", "-f", "{{.Image}}", live_db]).stdout.decode().strip()
    ram = int(next(line.split()[1] for line in Path("/proc/meminfo").read_text().splitlines()
                   if line.startswith("MemAvailable:"))) * 1024
    if ram < 350 * MIB or shutil.disk_usage(PILOT).free < 1024 * MIB:
        raise RuntimeError("Not enough host headroom for an isolated restore.")
    name = "zhixu-pilot-drill-" + secrets.token_hex(6)
    with tempfile.TemporaryDirectory(dir=PILOT, prefix=".drill-") as temporary:
        folder = Path(temporary)
        password = folder / "password"
        password.write_text(secrets.token_hex(24), encoding="utf-8")
        password.chmod(0o444)
        secret = "/run/secrets/mysql-root"
        started = False
        mounts = []
        if PROFILE:
            database = folder / "mysql"
            database.mkdir(mode=0o700)
            mounts = ["--mount", f"type=bind,src={database},dst=/var/lib/mysql"]
        try:
            run(["docker", "run", "-d", "--rm", "--name", name, "--network", "none",
                 "--memory", "384m", "--memory-swap", "384m", "--cpus", "0.5",
                 "--label", "zhixu.purpose=restore-drill", "--mount",
                 f"type=bind,src={password},dst={secret},readonly", *mounts,
                 "-e", f"MYSQL_ROOT_PASSWORD_FILE={secret}", "-e", "MYSQL_ROOT_HOST=localhost",
                 "-e", f"MYSQL_DATABASE={SCHEMA}", image, "--performance-schema=OFF",
                 "--innodb-buffer-pool-size=64M", "--innodb-redo-log-capacity=64M", "--disable-log-bin",
                 "--character-set-server=utf8mb4", "--collation-server=utf8mb4_0900_ai_ci",
                 "--mysqlx=0", "--max-connections=10"])
            started = True
            for _ in range(75):
                # TCP is disabled during MySQL's temporary initialization server.
                if run(["docker", "exec", name, "mysqladmin", "--protocol=tcp", "ping",
                        "--silent"], check=False, timeout=5).returncode == 0:
                    break
                time.sleep(1)
            else:
                raise RuntimeError("The isolated database did not finish initialization.")
            with checked_file(snapshot / "database.sql").open("rb") as source:
                mysql(name, secret, "mysql", "--binary-mode", SCHEMA, source=source, timeout=300)
            if query(name, secret, COUNTS).split("\t") != manifest["rowCounts"]:
                raise RuntimeError("Restored row counts differ from the snapshot.")
            restored = references(query(name, secret, REFERENCES))
            if set(restored) != set(manifest["objects"]):
                raise RuntimeError("Restored database references differ from the snapshot.")
            originals = folder / "originals"
            originals.mkdir()
            for key, (checksum, size) in restored.items():
                item = manifest["objects"][key]
                target = originals / key
                shutil.copyfile(snapshot / "objects" / key, target)
                if digest(target) != item["sha256"] or target.stat().st_size != item["bytes"]:
                    raise RuntimeError("Restored original failed independent verification.")
                if checksum and (checksum != item["sha256"] or size != item["bytes"]):
                    raise RuntimeError("Restored original differs from the restored database.")
            print(f"Isolated restore verified, {len(restored)} original objects.", flush=True)
        finally:
            if started:
                run(["docker", "stop", "-t", "10", name], timeout=25)


def main():
    global PROFILE
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("create").add_argument("--maintenance", action="store_true", required=True)
    for action in ["verify", "drill"]:
        commands.add_parser(action).add_argument("snapshot", type=Path)
    parser.add_argument("--key-file", type=Path)
    parser.add_argument("--key-version")
    args = parser.parse_args()
    if Path("/etc/zhixu/protected").exists():
        import preflight
        if not args.key_file or not args.key_version:
            parser.error("Encrypted backups required.")
        preflight.storage(PILOT)
        PROFILE = preflight.compose_files(PILOT)
    protection = None
    if args.key_file is not None or args.key_version is not None:
        import snapshot_vault
        if not args.key_file or not snapshot_vault.VERSION.fullmatch(args.key_version or ""):
            parser.error("Provide both --key-file and --key-version before the command.")
        if args.key_file.resolve().is_relative_to(PILOT.resolve()):
            parser.error("Keep backup keys outside the deployment directory.")
        protection = (args.key_version, snapshot_vault.key_bytes(args.key_file))
    elif os.getenv("ZHIXU_REQUIRE_ENCRYPTED_BACKUPS", "0") != "0":
        parser.error("Encrypted backups required.")
    with project_lock():
        if args.action == "create":
            create(protection)
        elif protection:
            if args.action == "verify":
                manifest = snapshot_vault.unpack(args.snapshot, *protection)
                print(f"Verified {len(manifest['objects'])} encrypted original objects.")
            else:
                with snapshot_vault.restored(args.snapshot, *protection, PILOT) as folder:
                    drill(folder)
        else:
            snapshot = args.snapshot.absolute()
            if args.action == "verify":
                print(f"Verified {len(verify(snapshot)['objects'])} original objects.")
            else:
                drill(snapshot)


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, KeyError, ValueError, subprocess.TimeoutExpired) as error:
        print(f"Pilot snapshot failed: {error}", file=sys.stderr)
        sys.exit(1)

