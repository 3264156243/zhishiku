"""Independent, authenticated erasure ledger and OFFLINE test-restore replay.

The vault is NOT a backup. Keep its key/head/files outside snapshot directories.
Replay deliberately only supports the disposable test schema at this stage.
"""
import argparse
from contextlib import contextmanager
import datetime as dt
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import threading
import uuid

from project_data import ROOT, command, load_config, snapshot_guard, sql, tables

HEX = re.compile('[a-f0-9]{64}')
RECEIPT_FIELDS = ('document_id', 'library_id', 'request_id', 'request_hash', 'source_version',
                  'actor', 'actor_name', 'reason', 'erased_at', 'logical_bytes', 'versions_erased')
SCRUB_TABLES = ('document_search_chunk', 'document_embedding_chunk', 'document_text_chunk',
                'revision_text_chunk', 'document_task', 'document_comment', 'reader_annotation',
                'document_share', 'document_edit_lease', 'document_tag', 'document_metadata_history',
                'document_metadata', 'document_review_reminder', 'personal_document_favorite')


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False).encode('utf-8')


def _unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError('Duplicate JSON property.')
        result[key] = value
    return result


def read_json(path):
    path = Path(path)
    if path.is_symlink() or not path.is_file() or path.stat().st_size > 64 * 1024 * 1024:
        raise ValueError('Ledger file unavailable or too large.')
    return json.loads(path.read_text(encoding='utf-8'), object_pairs_hook=_unique,
                      parse_constant=lambda _: (_ for _ in ()).throw(ValueError('Invalid JSON number.')))


def atomic(path, value):
    path = Path(path)
    if path.is_symlink():
        raise ValueError('Symbolic ledger path rejected.')
    temporary = path.with_name(path.name + '.' + uuid.uuid4().hex + '.tmp')
    try:
        with temporary.open('xb') as stream:
            stream.write(canonical(value))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def envelope(payload, key):
    return {'payload': payload, 'hmacSha256': hmac.new(key, canonical(payload), hashlib.sha256).hexdigest()}


def authenticate(value, key):
    if set(value) != {'payload', 'hmacSha256'} or not isinstance(value['hmacSha256'], str):
        raise ValueError('Invalid ledger envelope.')
    expected = hmac.new(key, canonical(value['payload']), hashlib.sha256).hexdigest()
    if not hmac.compare_digest(expected, value['hmacSha256']):
        raise ValueError('Ledger authentication failed.')
    return value['payload']


def vault_path(path):
    original = Path(path).absolute()
    if original.is_symlink():
        raise ValueError('Symbolic vault rejected.')
    resolved = original.resolve()
    if resolved.is_relative_to((ROOT / '.local/backups').resolve()):
        raise ValueError('Independent ledger must not be stored with snapshots.')
    return resolved


def key_of(vault):
    path = vault / 'key.bin'
    if path.is_symlink() or not path.is_file() or path.stat().st_size != 32:
        raise ValueError('A protected 256-bit vault key is required.')
    return path.read_bytes()


@contextmanager
def vault_lock(vault):
    lock = vault / '.export.lock'
    if lock.is_symlink():
        raise ValueError('Symbolic ledger lock rejected.')
    stream = lock.open('a+b')
    if stream.tell() == 0:
        stream.write(b'0')
        stream.flush()
    stream.seek(0)
    try:
        if os.name == 'nt':
            import msvcrt
            msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        stream.close()
        raise FileExistsError('Another ledger exporter owns the OS lock.') from None
    try:
        yield
    finally:
        stream.seek(0)
        if os.name == 'nt':
            msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)
        else:
            fcntl.flock(stream.fileno(), fcntl.LOCK_UN)
        stream.close()


def anchor(config):
    if 'data_recovery_state' not in tables(config):
        raise ValueError('An initialized V62 database identity is required; legacy snapshots need separate review.')
    rows = sql(config, 'SELECT instance_id FROM data_recovery_state WHERE id=1;')
    if len(rows) != 1 or str(uuid.UUID(rows[0][0])) != rows[0][0]:
        raise ValueError('Data instance identity missing.')
    return rows[0][0]


def initialize(config, vault):
    instance = anchor(config)
    vault = vault_path(vault)
    vault.mkdir(parents=True, exist_ok=False)
    with (vault / 'key.bin').open('xb') as stream:
        stream.write(secrets.token_bytes(32))
        stream.flush()
        os.fsync(stream.fileno())
    atomic(vault / 'identity.json', envelope({'format': 1, 'instance': instance}, key_of(vault)))
    return export(config, vault)


def json_query(query, statement):
    # JSON_OBJECT escapes embedded tabs/newlines in operator-entered reasons.
    return [json.loads(row[0]) for row in query(statement)]


def receipt_select(where=''):
    expressions = []
    for field in RECEIPT_FIELDS:
        expression = f"DATE_FORMAT(p.{field},'%Y-%m-%d %H:%i:%s.%f')" if field == 'erased_at' else 'p.' + field
        expressions.extend(["'" + field + "'", expression])
    return 'SELECT JSON_OBJECT(' + ','.join(expressions) + ') FROM document_purge p ' + where


def collect(config):
    query = lambda statement: sql(config, "SET time_zone='+00:00';" + statement)
    records = []
    for receipt in json_query(query, receipt_select('ORDER BY p.document_id;')):
        document = int(receipt['document_id'])
        identity = json_query(query, "SELECT JSON_OBJECT('library',library_id,'author',author_id,'created',"
                              f"DATE_FORMAT(created_at,'%Y-%m-%d %H:%i:%s.%f')) FROM knowledge_document WHERE id={document};")
        if len(identity) != 1:
            raise ValueError('Cannot export a tombstone without its immutable document identity.')
        objects = json_query(query, "SELECT JSON_OBJECT('key',object_key,'sha256',sha256,'bytes',byte_size) "
                             f'FROM purge_object_cleanup WHERE document_id={document} ORDER BY object_key;')
        records.append({'receipt': receipt, 'identity': identity[0], 'objects': objects})
    return records


def load_latest(vault):
    vault = vault_path(vault)
    key = key_of(vault)
    identity = authenticate(read_json(vault / 'identity.json'), key)
    head = authenticate(read_json(vault / 'head.json'), key)
    if set(head) != {'sequence', 'sha256'} or type(head['sequence']) is not int or head['sequence'] < 1 or not HEX.fullmatch(head['sha256']):
        raise ValueError('Invalid independent ledger head.')
    value = read_json(vault / f"ledger-{head['sequence']}.json")
    if hashlib.sha256(canonical(value)).hexdigest() != head['sha256']:
        raise ValueError('Ledger does not match independently retained latest head.')
    payload = authenticate(value, key)
    if payload.get('format') != 1 or payload.get('instance') != identity['instance'] or payload.get('sequence') != head['sequence']:
        raise ValueError('Ledger identity/sequence mismatch.')
    if not isinstance(payload.get('records'), list) or len(payload['records']) > 100000:
        raise ValueError('Invalid ledger size.')
    seen = set()
    for record in payload['records']:
        validate_record(record)
        document = record['receipt']['document_id']
        if document in seen:
            raise ValueError('Duplicate destruction record.')
        seen.add(document)
    return payload, head['sha256']


def validate_record(record):
    if set(record) != {'receipt', 'identity', 'objects'}:
        raise ValueError('Invalid destruction record.')
    receipt = record['receipt']
    if set(receipt) != set(RECEIPT_FIELDS):
        raise ValueError('Invalid receipt fields.')
    for name in ('document_id', 'library_id', 'source_version', 'logical_bytes', 'versions_erased'):
        if type(receipt[name]) is not int or receipt[name] < (1 if name.endswith('_id') else 0) or receipt[name] > 2**63-1:
            raise ValueError('Invalid receipt integer.')
    if str(uuid.UUID(receipt['request_id'])) != receipt['request_id'] or not HEX.fullmatch(receipt['request_hash']):
        raise ValueError('Invalid receipt request identity.')
    for name, size in (('actor',64), ('actor_name',200), ('reason',1000)):
        if not isinstance(receipt[name], str) or not 1 <= len(receipt[name]) <= size:
            raise ValueError('Invalid receipt text.')
    dt.datetime.strptime(receipt['erased_at'], '%Y-%m-%d %H:%M:%S.%f')
    identity = record['identity']
    if set(identity) != {'library', 'author', 'created'} or identity['library'] != receipt['library_id'] or type(identity['author']) is not int or identity['author'] < 1:
        raise ValueError('Invalid document identity.')
    dt.datetime.strptime(identity['created'], '%Y-%m-%d %H:%M:%S.%f')
    objects = record['objects']
    if not isinstance(objects, list) or len({o['key'] for o in objects}) != len(objects):
        raise ValueError('Invalid object set.')
    for item in objects:
        validate_object(item)


def validate_object(item):
    if set(item) != {'key','sha256','bytes'} or not re.fullmatch('[a-f0-9]{32}', item['key']) or not HEX.fullmatch(item['sha256']) or type(item['bytes']) is not int or not 0 <= item['bytes'] <= 2**63-1:
        raise ValueError('Invalid object reference.')


def export(config, vault, pending_only=False):
    vault = vault_path(vault)
    key = key_of(vault)
    identity = authenticate(read_json(vault / 'identity.json'), key)
    if identity['instance'] != anchor(config):
        raise ValueError('Source database differs from vault identity.')
    with vault_lock(vault), snapshot_guard(config):
        available = tables(config)
        if pending_only and not sql(config, "SELECT document_id FROM purge_ledger_outbox WHERE state='PENDING' AND next_attempt_at<=CURRENT_TIMESTAMP(6) LIMIT 1;"):
            return None
        previous, _ = load_latest(vault) if (vault / 'head.json').exists() else ({'sequence': 0, 'records': []}, '')
        merged = {r['receipt']['document_id']: r for r in previous['records']}
        for record in collect(config):
            validate_record(record)
            document = record['receipt']['document_id']
            if document in merged:
                prior = merged[document]
                if any(canonical(prior[n]) != canonical(record[n]) for n in ('receipt', 'identity')):
                    raise ValueError('Destruction history conflict; independent ledger was not overwritten.')
                objects = {o['key']: o for o in prior['objects']}
                for item in record['objects']:
                    if item['key'] in objects and objects[item['key']] != item:
                        raise ValueError('Independent object digest conflict.')
                    objects[item['key']] = item
                record['objects'] = [objects[n] for n in sorted(objects)]
            merged[document] = record
        payload = {'format': 1, 'instance': identity['instance'], 'sequence': previous['sequence'] + 1,
                   'exportedAt': dt.datetime.now(dt.timezone.utc).isoformat(),
                   'records': [merged[n] for n in sorted(merged)]}
        value = envelope(payload, key)
        if len(merged) > 100000 or len(canonical(value)) > 64 * 1024 * 1024:
            raise ValueError('Ledger capacity limit reached; head was not advanced. Partitioning needs separate implementation.')
        sha = hashlib.sha256(canonical(value)).hexdigest()
        atomic(vault / f"ledger-{payload['sequence']}.json", value)
        atomic(vault / 'head.json', envelope({'sequence': payload['sequence'], 'sha256': sha}, key))
        acknowledged = ''
        if 'purge_ledger_outbox' in available:
            acknowledged = ("UPDATE purge_ledger_outbox o JOIN document_purge p ON p.document_id=o.document_id AND p.request_hash=o.request_hash "
                            "SET o.state='SYNCED',o.last_code=NULL,o.synced_at=CURRENT_TIMESTAMP(6),o.ledger_sha256='" + sha + "' WHERE o.state='PENDING';"
                            "UPDATE purge_ledger_worker_state SET last_success_at=CURRENT_TIMESTAMP(6) WHERE id=1;")
        sql(config, "START TRANSACTION; UPDATE data_recovery_state SET ledger_enabled=TRUE WHERE id=1;"
            + acknowledged + "INSERT INTO audit_event(actor,action,resource_type,resource_id) VALUES ('recovery-operator','PURGE_LEDGER_EXPORTED','LEDGER','" + sha + "'); COMMIT;")
        return {'records': len(merged), 'sequence': payload['sequence'], 'sha256': sha}


def literal(value):
    if value is None:
        return 'NULL'
    if type(value) is int:
        return str(value)
    return "CONVERT(X'" + str(value).encode('utf-8').hex() + "' USING utf8mb4)"


class Transaction:
    """One mysql connection, bounded waits, fail on SQL errors; never reconnect a transaction."""
    def __init__(self, config):
        args, environment = command(config)
        self.process = subprocess.Popen(args + ['--unbuffered', '--skip-reconnect'], stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                        text=True, encoding='utf-8', env=environment)

    def query(self, statement):
        marker = uuid.uuid4().hex
        timer = threading.Timer(30, self.process.kill)
        timer.start()
        try:
            self.process.stdin.write(statement + "\nSELECT '" + marker + "';\n")
            self.process.stdin.flush()
            result = []
            while True:
                line = self.process.stdout.readline()
                if not line:
                    raise RuntimeError('Offline recovery SQL failed; transaction rolled back. Details suppressed.')
                if line.strip() == marker:
                    return [row.split('\t') for row in result]
                result.append(line.rstrip('\n'))
        finally:
            timer.cancel()

    def __enter__(self):
        self.query("SET time_zone='+00:00'; SET SESSION innodb_lock_wait_timeout=10; START TRANSACTION;")
        if self.query('SELECT id FROM storage_snapshot_guard WHERE id=1 FOR UPDATE;') != [['1']]:
            self.process.kill()
            self.process.wait(timeout=5)
            raise ValueError('Offline recovery storage guard is missing.')
        return self

    def __exit__(self, kind, value, trace):
        try:
            if self.process.poll() is None:
                self.query('ROLLBACK;' if kind else 'COMMIT;')
        finally:
            if self.process.poll() is None:
                self.process.stdin.close()
                self.process.wait(timeout=5)
            self.process.stdout.close()


def offline_target(config):
    if config['_schema'] != 'zhixu_security_test':
        raise ValueError('Replay only supports the dedicated disposable test schema.')
    for port in (8080, 8081):
        with socket.socket() as probe:
            if probe.connect_ex(('127.0.0.1', port)) == 0:
                raise ValueError('Stop local applications before offline ledger replay.')


def apply(config, vault, expected):
    offline_target(config)
    ledger, sha = load_latest(vault)
    if sha != expected or ledger['instance'] != anchor(config):
        raise ValueError('Expected head or restored data identity mismatch.')
    counts = {'applied': 0, 'alreadyApplied': 0, 'absentDocuments': 0, 'queuedObjects': 0}
    available = tables(config)
    has_outbox = 'purge_ledger_outbox' in available
    scrub_tables = (*SCRUB_TABLES, *([t for t in ['governance_notice_delivery','document_review_event','document_review_assignment','web_capture_result','embedding_target_job','embedding_target_chunk','embedding_target_generation','embedding_job_stage','embedding_job','embedding_snapshot_chunk','embedding_index_snapshot','embedding_index_publication'] if t in available]))
    def synchronized(tx, document, request_hash):
        if not has_outbox:
            return
        existing = tx.query(f'SELECT request_hash FROM purge_ledger_outbox WHERE document_id={document};')
        if existing and existing[0][0] != request_hash:
            raise ValueError('Restored outbox identity conflicts with receipt.')
        tx.query('INSERT INTO purge_ledger_outbox(document_id,request_hash,state,synced_at,ledger_sha256) VALUES ('
                 + ','.join(literal(v) for v in (document, request_hash, 'SYNCED')) + ',CURRENT_TIMESTAMP(6),'
                 + literal(sha) + ') ON DUPLICATE KEY UPDATE state=\'SYNCED\',last_code=NULL,synced_at=CURRENT_TIMESTAMP(6),ledger_sha256='
                 + literal(sha) + ';')
    with Transaction(config) as tx:
        for record in ledger['records']:
            receipt, identity = record['receipt'], record['identity']
            doc = receipt['document_id']
            existing = json_query(tx.query, receipt_select(f'WHERE p.document_id={doc};'))
            if existing and canonical(existing[0]) != canonical(receipt):
                raise ValueError('Restored destruction receipt conflicts with independent ledger.')
            current = json_query(tx.query, "SELECT JSON_OBJECT('library',library_id,'author',author_id,'created',"
                                 f"DATE_FORMAT(created_at,'%Y-%m-%d %H:%i:%s.%f')) FROM knowledge_document WHERE id={doc} FOR UPDATE;")
            if current and canonical(current[0]) != canonical(identity):
                raise ValueError('Restored document identity conflict; service must remain offline.')
            if tx.query(f'SELECT document_id FROM document_retention_hold WHERE document_id={doc} AND active=TRUE FOR UPDATE;'):
                raise ValueError('Restored active retention hold requires independent review; no automatic override.')
            if existing:
                # Existing tombstones must still be empty; never trust a corrupted marker alone.
                if tx.query(f"SELECT id FROM knowledge_document WHERE id={doc} AND (byte_size<>0 OR LENGTH(content)<>0 OR LENGTH(original_data)<>0 OR object_key IS NOT NULL);"):
                    raise ValueError('Existing tombstone contains unexpected content.')
                if tx.query(f"SELECT document_id FROM document_revision WHERE document_id={doc} AND (byte_size<>0 OR LENGTH(content)<>0 OR LENGTH(original_data)<>0 OR object_key IS NOT NULL OR purged_at IS NULL);"):
                    raise ValueError('Existing tombstone contains unexpected revision payload.')
                for table in scrub_tables:
                    if tx.query(f'SELECT document_id FROM {table} WHERE document_id={doc} LIMIT 1;'):
                        raise ValueError('Existing tombstone contains unexpected attached content.')
                if tx.query(f'SELECT c.session_id FROM upload_chunk c JOIN upload_session u ON u.id=c.session_id WHERE u.document_id={doc} LIMIT 1;'):
                    raise ValueError('Existing tombstone still contains upload chunks.')
                counts['alreadyApplied'] += 1
                synchronized(tx, doc, receipt['request_hash'])
                continue
            objects = {o['key']: o for o in record['objects']}
            if current:
                refs = json_query(tx.query, "SELECT JSON_OBJECT('key',object_key,'sha256',sha256,'bytes',byte_size) FROM ("
                                  f'SELECT object_key,sha256,byte_size FROM knowledge_document WHERE id={doc} UNION ALL '
                                  f'SELECT object_key,sha256,byte_size FROM document_revision WHERE document_id={doc} UNION ALL '
                                  f'SELECT c.object_key,c.sha256,c.byte_size FROM upload_chunk c JOIN upload_session u ON u.id=c.session_id WHERE u.document_id={doc}'
                                  ') r WHERE object_key IS NOT NULL;')
                for item in refs:
                    validate_object(item)
                    if item['key'] in objects and item != objects[item['key']]:
                        raise ValueError('Restored object digest conflict.')
                    objects[item['key']] = item
                for row in tx.query(f'SELECT source_object_key FROM document_task WHERE document_id={doc} AND source_object_key IS NOT NULL;'):
                    if row[0] not in objects:
                        raise ValueError('Restored task source has no verified object metadata.')
                amount = int(tx.query(f'SELECT COALESCE(SUM(byte_size),0) FROM document_revision WHERE document_id={doc} AND purged_at IS NULL;')[0][0])
                represented = tx.query(f'SELECT r.document_id FROM document_revision r JOIN knowledge_document d ON d.id=r.document_id AND d.content_revision=r.revision_number WHERE d.id={doc} AND r.purged_at IS NULL;')
                if not represented:
                    amount += int(tx.query(f'SELECT byte_size FROM knowledge_document WHERE id={doc};')[0][0])
                library = receipt['library_id']
                capacity = tx.query(f'SELECT used_bytes FROM knowledge_library WHERE id={library} FOR UPDATE;')
                if not capacity or int(capacity[0][0]) < amount:
                    raise ValueError('Restored capacity accounting conflict.')
                tx.query(f'UPDATE knowledge_library SET used_bytes=used_bytes-{amount},version=version+1 WHERE id={library};')
                tx.query(f'DELETE FROM upload_chunk WHERE session_id IN (SELECT id FROM upload_session WHERE document_id={doc});')
                # Match the online erasure contract; payload never appears in the ledger.
                erased_sha = hashlib.sha256(canonical(['purged', doc])).hexdigest()
                tx.query(f"UPDATE upload_session SET filename='已永久删除',sha256='{erased_sha}',state='CANCELLED' WHERE document_id={doc};")
                for table in scrub_tables:
                    tx.query(f'DELETE FROM {table} WHERE document_id={doc};')
                when = literal(receipt['erased_at'])
                tx.query("UPDATE document_revision SET content='',original_data=X'',object_key=NULL,locations_json=NULL,warnings_json=NULL,"
                         f"filename='已永久删除',change_note='',sha256='{erased_sha}',byte_size=0,purged_at={when},version=version+1 WHERE document_id={doc};")
                tx.query("UPDATE knowledge_document SET title='已永久删除资料',filename='已永久删除',content='',original_data=X'',object_key=NULL,locations_json=NULL,"
                         f"warnings_json=NULL,media_type='text/plain',parse_state='CANCELLED',sha256='{erased_sha}',byte_size=0,deleted_at=COALESCE(deleted_at,{when}),version=version+1 WHERE id={doc};")
            else:
                counts['absentDocuments'] += 1
            tx.query('INSERT INTO document_purge(' + ','.join(RECEIPT_FIELDS) + ') VALUES (' + ','.join(literal(receipt[n]) for n in RECEIPT_FIELDS) + ');')
            synchronized(tx, doc, receipt['request_hash'])
            for item in objects.values():
                # Even an object already removed in the newer timeline may reappear in this backup.
                tx.query('INSERT INTO purge_object_cleanup(document_id,object_key,sha256,byte_size,next_attempt_at) VALUES ('
                         + ','.join(literal(v) for v in (doc, item['key'], item['sha256'], item['bytes'])) + ',CURRENT_TIMESTAMP(6));')
            counts['queuedObjects'] += len(objects)
            tx.query(f"INSERT INTO audit_event(actor,action,resource_type,resource_id) VALUES ('recovery-operator','DESTRUCTION_LEDGER_REAPPLIED','DOCUMENT','{doc}');")
            counts['applied'] += 1
        tx.query(f"UPDATE data_recovery_state SET ledger_enabled=TRUE,applied_ledger_sha256='{sha}' WHERE id=1;")
    # A receipt may describe a document created after the old snapshot. Reserve that ID range
    # so future AUTO_INCREMENT uploads cannot accidentally inherit a historical tombstone.
    floor = int(sql(config, 'SELECT COALESCE(MAX(document_id),0)+1 FROM document_purge;')[0][0])
    current_sequence = int(sql(config, "SET SESSION information_schema_stats_expiry=0; SELECT AUTO_INCREMENT FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='knowledge_document';")[0][0])
    if floor > current_sequence:
        sql(config, f'ALTER TABLE knowledge_document AUTO_INCREMENT={floor};', migration=True)
    return dict(counts, ledgerSha256=sha, ledgerSequence=ledger['sequence'])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['init', 'export', 'verify', 'apply'])
    parser.add_argument('--config', type=Path, default=ROOT / '.local/application.properties')
    parser.add_argument('--vault', type=Path, required=True)
    parser.add_argument('--expected-head')
    args = parser.parse_args()
    if args.action == 'verify':
        ledger, sha = load_latest(args.vault)
        print(f"Authenticated latest ledger: records={len(ledger['records'])}, sequence={ledger['sequence']}, sha256={sha}")
        return
    config = load_config(args.config)
    if args.action == 'init':
        result = initialize(config, args.vault)
    elif args.action == 'export':
        result = export(config, args.vault)
    else:
        if not args.expected_head or not HEX.fullmatch(args.expected_head):
            raise ValueError('Replay needs the independently verified latest head SHA256.')
        result = apply(config, args.vault, args.expected_head)
        if config.get('knowledge.recovery.required-ledger-sha256'):
            # Finalize only the existing offline restore configuration after a committed replay.
            config['knowledge.recovery.required-ledger-sha256'] = result['ledgerSha256']
            temporary = args.config.with_name(args.config.name + '.' + uuid.uuid4().hex + '.tmp')
            try:
                with temporary.open('x', encoding='utf-8') as stream:
                    stream.write(''.join(k+'='+v+'\n' for k,v in config.items() if not k.startswith('_')))
                    stream.flush()
                    os.fsync(stream.fileno())
                os.replace(temporary, args.config)
            finally:
                temporary.unlink(missing_ok=True)
    print(json.dumps(result))


if __name__ == '__main__':
    main()
