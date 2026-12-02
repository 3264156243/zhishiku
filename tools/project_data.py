"""Local project data operations. Runtime and migration credentials stay in private config."""
import hashlib
from contextlib import contextmanager
import threading
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import time
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
MYSQL = Path(r'C:\Program Files\MySQL\MySQL Server 8.0\bin')
KEY = re.compile('[a-f0-9]{32}')


def load_config(path):
    config = dict(line.split('=', 1) for line in Path(path).read_text(encoding='utf-8-sig').splitlines()
                  if '=' in line and not line.startswith('#'))
    address = urlsplit(config['spring.datasource.url'].removeprefix('jdbc:'))
    schema = address.path.lstrip('/')
    if address.hostname != '127.0.0.1' or address.port != 3306 or schema not in {'zhixu_dev', 'zhixu_security_test'}:
        raise ValueError('Data operations require a recognized local project database.')
    config['_schema'] = schema
    return config


def command(config, migration=False):
    prefix = 'spring.flyway' if migration else 'spring.datasource'
    account = config[prefix + ('.user' if migration else '.username')]
    password = config[prefix + '.password']
    args = [str(MYSQL / 'mysql.exe'), '--host=127.0.0.1', '--port=3306', '--user=' + account,
            '--database=' + config['_schema'], '--default-character-set=utf8mb4', '--batch', '--raw', '--skip-column-names']
    return args, dict(os.environ, MYSQL_PWD=password)


def sql(config, statement, migration=False):
    args, environment = command(config, migration)
    result = subprocess.run(args, input=statement, encoding='utf-8', capture_output=True, env=environment, timeout=300)
    if result.returncode:
        raise RuntimeError('Project database operation failed; credentials and data output suppressed.')
    return [line.split('\t') for line in result.stdout.strip().splitlines()] if result.stdout.strip() else []


def tables(config):
    return {row[0] for row in sql(config, 'SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE();')}


def storage_root(config):
    location = Path(config.get('knowledge.storage.root', str(ROOT / '.local/storage')))
    return (location if location.is_absolute() else ROOT / 'backend' / location).resolve()


def digest(path):
    value = hashlib.sha256()
    with Path(path).open('rb') as source:
        for block in iter(lambda: source.read(1024 * 1024), b''):
            value.update(block)
    return value.hexdigest()


def references(config, temporary=True):
    available = tables(config)
    result = []
    for table, kind in [('knowledge_document', 'document'), ('document_revision', 'revision'), ('upload_chunk', 'upload')]:
        if table not in available or (kind == 'upload' and not temporary):
            continue
        result.extend({'key': key, 'sha256': sha, 'bytes': int(size), 'kind': kind}
                      for key, sha, size in sql(config, f'SELECT object_key,sha256,byte_size FROM {table} WHERE object_key IS NOT NULL;'))
    task_columns = {row[0] for row in sql(config, "SELECT column_name FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='document_task';")}
    if 'source_object_key' in task_columns:
        known = {item['key'] for item in result}
        for row in sql(config, 'SELECT DISTINCT source_object_key FROM document_task WHERE source_object_key IS NOT NULL;'):
            if row[0] not in known:
                result.append({'key': row[0], 'sha256': None, 'bytes': None, 'kind': 'task'})
    return result


def audit(config, temporary=True):
    folder = storage_root(config)
    references_by_key = {}
    issues = []
    for item in references(config, temporary):
        key = item['key']
        if not KEY.fullmatch(key) or item['sha256'] is None or not re.fullmatch('[a-f0-9]{64}', item['sha256']) or item['bytes'] < 0:
            issues.append({'kind': 'invalidReference', 'key': key})
            continue
        previous = references_by_key.get(key)
        if previous and (previous['sha256'], previous['bytes']) != (item['sha256'], item['bytes']):
            issues.append({'kind': 'conflictingReference', 'key': key})
        references_by_key[key] = item
    verified = []
    for key, expected in references_by_key.items():
        path = folder / key
        if path.is_symlink():
            issues.append({'kind': 'symbolicReference', 'key': key})
        elif not path.is_file():
            issues.append({'kind': 'missing', 'key': key})
        elif path.stat().st_size != expected['bytes'] or digest(path) != expected['sha256']:
            issues.append({'kind': 'corrupt', 'key': key})
        else:
            verified.append(expected)
    unreferenced = []
    staging = []
    now = time.time()
    if folder.exists():
        for path in folder.iterdir():
            if path.is_file() and not path.is_symlink():
                item = {'key': path.name, 'ageHours': round((now - path.stat().st_mtime) / 3600, 2)}
                if KEY.fullmatch(path.name) and path.name not in references_by_key:
                    unreferenced.append(item)
                elif re.fullmatch('[a-f0-9]{32}[.]part', path.name):
                    staging.append(item)
    return {'schema': config['_schema'], 'valid': not issues, 'referencedObjects': len(references_by_key),
            'verifiedObjects': len(verified), 'issues': issues, 'objects': verified,
            'unreferenced': unreferenced, 'staging': staging,
            'reviewCandidatesOver24Hours': sum(item['ageHours'] >= 24 for item in unreferenced)}


def reset_transient_sql(config):
    available = tables(config)
    lines = ['START TRANSACTION;']
    if 'purge_ledger_worker_state' in available:
        lines.append('UPDATE purge_ledger_worker_state SET last_seen_at=NULL WHERE id=1;')
    if 'upload_session' in available:
        lines.extend(['DELETE FROM upload_chunk;', 'DELETE FROM upload_session;', 'UPDATE knowledge_library SET reserved_bytes=0;'])
    if 'embedding_job' in available:
        lines.append("UPDATE embedding_job SET state='QUEUED',attempts=GREATEST(attempts-1,0),lease_token=NULL,lease_until=NULL,version=version+1 WHERE state='RUNNING';")
    if 'document_task' in available:
        lines.append("UPDATE document_task SET state='QUEUED',attempts=GREATEST(attempts-1,0),lease_token=NULL,lease_until=NULL,version=version+1 WHERE state='RUNNING';")
        lines.append("UPDATE knowledge_document SET parse_state='QUEUED' WHERE parse_state='RUNNING';")
    if 'document_revision' in available:
        columns = {row[0] for row in sql(config, "SELECT column_name FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='document_revision';")}
        if 'parse_state' in columns:
            lines.append("UPDATE document_revision SET parse_state='QUEUED',version=version+1 WHERE state='DRAFT' AND parse_state='RUNNING';")
    return '\n'.join(lines + ['COMMIT;']) + '\n'


@contextmanager
def snapshot_guard(config):
    """Share the database guard used by revision cleanup for snapshot consistency."""
    if 'storage_snapshot_guard' not in tables(config):
        yield
        return
    args, environment = command(config)
    process = subprocess.Popen(args + ['--unbuffered', '--skip-reconnect'], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.DEVNULL, text=True, encoding='utf-8', env=environment)
    watchdog = threading.Timer(20, process.kill)
    watchdog.start()
    try:
        process.stdin.write('SET SESSION innodb_lock_wait_timeout=10;\nSTART TRANSACTION;\nSELECT id FROM storage_snapshot_guard WHERE id=1 FOR UPDATE;\n')
        process.stdin.flush()
        if process.stdout.readline().strip() != '1':
            raise RuntimeError('Snapshot guard could not be acquired; retry after active cleanup completes.')
        watchdog.cancel()
        yield
        # Prove this exact connection still owns the guard before marking a snapshot complete.
        if process.poll() is not None:
            raise RuntimeError('Snapshot guard connection was lost; snapshot remains incomplete.')
        watchdog = threading.Timer(5, process.kill)
        watchdog.start()
        process.stdin.write('SELECT 1;\n')
        process.stdin.flush()
        if process.stdout.readline().strip() != '1':
            raise RuntimeError('Snapshot guard verification failed; snapshot remains incomplete.')
        watchdog.cancel()
    finally:
        watchdog.cancel()
        if process.poll() is None:
            process.stdin.close()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        process.stdout.close()


def backup(config, directory):
    with snapshot_guard(config):
        manifest = backup_locked(config, directory)
    (Path(directory) / 'manifest.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding='utf-8')
    return manifest


def backup_locked(config, directory):
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=False)
    database_file = directory / 'database.sql'
    args = [str(MYSQL / 'mysqldump.exe'), '--host=127.0.0.1', '--port=3306',
            '--user=' + config['spring.datasource.username'], '--single-transaction', '--skip-lock-tables', '--skip-add-locks',
            '--no-tablespaces', '--set-gtid-purged=OFF', '--default-character-set=utf8mb4', '--skip-triggers', '--skip-extended-insert', '--hex-blob', config['_schema']]
    with database_file.open('xb') as output:
        result = subprocess.run(args, stdout=output, stderr=subprocess.PIPE,
                                env=dict(os.environ, MYSQL_PWD=config['spring.datasource.password']), timeout=300)
    if result.returncode:
        raise RuntimeError('Database snapshot failed; details suppressed.')
    with database_file.open('ab') as output:
        output.write(reset_transient_sql(config).encode('utf-8'))
    checked = audit(config, temporary=False)
    if not checked['valid']:
        raise RuntimeError('Durable object verification failed. Snapshot is incomplete.')
    objects = directory / 'objects'
    objects.mkdir()
    for item in checked['objects']:
        target = objects / item['key']
        shutil.copyfile(storage_root(config) / item['key'], target)
        if target.stat().st_size != item['bytes'] or digest(target) != item['sha256']:
            raise RuntimeError('Copied original verification failed. Snapshot is incomplete.')
    manifest = {'formatVersion': 2, 'schema': config['_schema'], 'databaseFile': 'database.sql',
                'databaseSha256': digest(database_file), 'objects': checked['objects'],
                'restoredUploadSessions': 'cleared', 'runningTasks': 'requeued', 'durableReferencesVerified': True}
    if 'data_recovery_state' in tables(config):
        anchor = sql(config, 'SELECT instance_id,ledger_enabled FROM data_recovery_state WHERE id=1;')
        if len(anchor) != 1:
            raise ValueError('Recovery identity missing; initialize the application before backup.')
        manifest['dataInstance'] = anchor[0][0]
        manifest['purgeLedgerRequired'] = anchor[0][1] == '1'
    return manifest
