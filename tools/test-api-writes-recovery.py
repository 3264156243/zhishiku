"""Replay V27 -> V28 and verify restored write idempotency only on the test schema."""
import datetime
import importlib.util
import json
import socket
import subprocess
import time
import urllib.request
import uuid
from contextlib import contextmanager
from project_data import ROOT, audit, backup, load_config, sql


@contextmanager
def application(config_path, log_path):
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0
    with log_path.open('wb') as log:
        process = subprocess.Popen([
            r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
            str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
            '--server.port=8081', '--knowledge.tasks.enabled=false',
            '--spring.config.import=file:' + str(config_path).replace('\\', '/'),
        ], cwd=ROOT / 'backend', stdout=log, stderr=subprocess.STDOUT,
            creationflags=subprocess.CREATE_NO_WINDOW)
        try:
            for _ in range(90):
                assert process.poll() is None, 'Inspect the private recovery log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            break
                except Exception:
                    time.sleep(.5)
            else:
                raise RuntimeError('Isolated recovery startup timeout')
            yield
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=30)


def verify_replay(fixture):
    base = f'http://127.0.0.1:8081/api/open/v1/libraries/{fixture["library"]}/documents'
    boundary = 'zhixu' + uuid.uuid4().hex
    body = (
        ('--' + boundary + '\r\nContent-Disposition: form-data; name="file"; filename="接口制度.txt"\r\n'
         'Content-Type: text/plain\r\n\r\n').encode()
        + ('开放接口制度正文。\n' * 18000).encode()
        + ('\r\n--' + boundary + '--\r\n').encode()
    )
    request = urllib.request.Request(base, data=body, method='POST', headers={
        'Authorization': 'Bearer ' + fixture['authorKey'],
        'Idempotency-Key': fixture['uploadKey'],
        'Content-Type': 'multipart/form-data; boundary=' + boundary,
    })
    with urllib.request.urlopen(request, timeout=20) as response:
        assert response.status == 200
        assert json.load(response)['data'] == dict(fixture['original'], replayed=True)
    for key, request_id, version, action, expected_status in [
        ('authorKey', fixture['submitKey'], 0, 'submit', 'PENDING'),
        ('reviewKey', fixture['reviewRequestKey'], 1, 'approve', 'PUBLISHED'),
    ]:
        request = urllib.request.Request(base + f'/{fixture["document"]}/transition',
            data=json.dumps({'version': version, 'action': action}).encode(), method='POST',
            headers={'Authorization': 'Bearer ' + fixture[key], 'Idempotency-Key': request_id,
                     'Content-Type': 'application/json'})
        with urllib.request.urlopen(request, timeout=20) as response:
            result = json.load(response)['data']
            assert result['replayed'] and result['status'] == expected_status
            assert result['version'] == version + 1


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0, 'Stop the isolated application before migration replay'
    fixture = json.loads((ROOT / '.local/api-writes-fixture.json').read_text(encoding='utf-8'))
    assert fixture['schema'] == 'zhixu_security_test'
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['28']]
    queries = [
        'SELECT * FROM knowledge_document ORDER BY id;',
        'SELECT * FROM knowledge_library ORDER BY id;',
        'SELECT * FROM library_member ORDER BY library_id,user_id;',
        'SELECT * FROM api_credential ORDER BY id;',
        'SELECT * FROM api_credential_scope ORDER BY credential_id,scope;',
        'SELECT * FROM api_credential_library ORDER BY credential_id,library_id;',
        'SELECT * FROM personal_note ORDER BY id;',
        'SELECT * FROM conversation_turn ORDER BY id;',
        'SELECT * FROM model_call ORDER BY id;',
        'SELECT * FROM audit_event ORDER BY id;',
    ]
    request_query = 'SELECT * FROM api_write_request ORDER BY credential_id,key_hash;'
    before = [sql(config, query) for query in queries]
    requests = sql(config, request_query)
    assert all(before) and len(requests) == 3
    dev = load_config(ROOT / '.local/application.properties')
    dev_queries = queries + ['SELECT * FROM flyway_schema_history ORDER BY installed_rank;']
    dev_before = [sql(dev, query) for query in dev_queries]
    snapshot = ROOT / '.local/backups' / ('api_writes_' + uuid.uuid4().hex)
    manifest = backup(config, snapshot)
    assert manifest['objects'] and audit(config)['valid']
    sql(config, "DROP TABLE api_write_request; DELETE FROM flyway_schema_history WHERE version='28';", migration=True)
    with application(config_path, ROOT / '.local/migration-api-writes.log'):
        assert [sql(config, query) for query in queries] == before
        assert sql(config, 'SELECT COUNT(*) FROM api_write_request;') == [['0']]
        assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['28']]
    migration_checks = [
        'V27 accounts, library roles, credentials and grants preserved',
        'documents, quota, notes, conversations, model ledger and audit preserved',
        'V28 creates empty write request table and applies successfully',
    ]
    spec = importlib.util.spec_from_file_location('write_restore', ROOT / 'tools/restore-test.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)

    def restore_and_verify(label):
        destination = ROOT / '.local/restore-drill' / (label + '_' + uuid.uuid4().hex)
        restored = module.restore(snapshot, config_path, destination)
        assert [sql(config, query) for query in queries] == before
        assert sql(config, request_query) == requests
        checked = audit(load_config(restored['config']))
        assert checked['valid'] and checked['verifiedObjects'] == len(manifest['objects'])
        with application(restored['config'], destination / 'backend.log'):
            verify_replay(fixture)
            assert sql(config, 'SELECT COUNT(*) FROM api_write_request;') == [['3']]
            assert sql(config, 'SELECT * FROM knowledge_document ORDER BY id;') == before[0]
            assert sql(config, 'SELECT * FROM knowledge_library ORDER BY id;') == before[1]
        return checked['verifiedObjects']

    restore_and_verify('write_migration')
    migration_checks.append('original V28 fixture restored and real HTTP retries return original results after restart')
    sql(config, "START TRANSACTION; UPDATE api_write_request SET request_hash=REPEAT('0',64),result_version=99,result_status='DRAFT'; UPDATE knowledge_document SET version=99,status='DRAFT'; UPDATE knowledge_library SET used_bytes=0; DELETE FROM audit_event; COMMIT;")
    assert sql(config, request_query) != requests
    assert sql(config, queries[0]) != before[0]
    assert sql(config, queries[1]) != before[1]
    assert sql(config, queries[-1]) != before[-1]
    originals = restore_and_verify('write_mutation')
    assert [sql(dev, query) for query in dev_queries] == dev_before
    migration_checks.append('development database and schema unchanged throughout migration and recovery')
    restore_checks = [
        'request digests, status snapshots and versions restored after actual mutation',
        'document status, versions, quota and audit restored after actual mutation',
        'stored original checksums verified',
        'real HTTP upload, submit and approve replay original results after restart',
        'replay creates no additional documents, request records or quota charges',
        'development database unchanged',
    ]
    now = datetime.datetime.now().astimezone().isoformat()
    for filename, checks, extra in [
        ('migration-api-writes.json', migration_checks, {'from': 27, 'to': 28}),
        ('api-writes-restore-summary.json', restore_checks, {'verifiedOriginals': originals, 'requestRows': len(requests)}),
    ]:
        result = dict(recordedAt=now, schema='zhixu_security_test', passed=len(checks), failed=0, checks=checks, **extra)
        (ROOT / 'docs/evidence' / filename).write_text(json.dumps(result, indent=2), encoding='utf-8')
    print('V27 -> V28 migration: 5 checks passed. Mutated data recovery: 6 checks passed.')


if __name__ == '__main__':
    main()
