"""Mutate credential hashes and grants, restore, and verify real authenticated API access."""
import datetime
import importlib.util
import json
import socket
import subprocess
import time
import urllib.request
import uuid
from project_data import ROOT, audit, backup, load_config, sql


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0
    queries = ['SELECT * FROM api_credential ORDER BY id;', 'SELECT * FROM api_credential_scope ORDER BY credential_id,scope;',
               'SELECT * FROM api_credential_library ORDER BY credential_id,library_id;',
               'SELECT * FROM audit_event ORDER BY id;', 'SELECT * FROM knowledge_document ORDER BY id;']
    before = [sql(config, query) for query in queries]
    assert len(before[0]) >= 3 and before[1] and before[2]
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, queries[-1])
    snapshot = ROOT / '.local/backups' / ('api_credentials_' + uuid.uuid4().hex)
    manifest = backup(config, snapshot)
    assert len(manifest['objects']) >= 1, 'Browser fixtures must include a stored original'
    assert audit(config)['valid']
    sql(config, "START TRANSACTION; UPDATE api_credential SET secret_hash=REPEAT('0',64),revoked_at=CURRENT_TIMESTAMP(6),version=version+9; DELETE FROM api_credential_scope; DELETE FROM api_credential_library; DELETE FROM audit_event; COMMIT;")
    for index in range(4):
        assert sql(config, queries[index]) != before[index]
    spec = importlib.util.spec_from_file_location('api_restore', ROOT / 'tools/restore-test.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    destination = ROOT / '.local/restore-drill' / ('api_credentials_' + uuid.uuid4().hex)
    restored = module.restore(snapshot, config_path, destination)
    assert [sql(config, query) for query in queries] == before
    objects = audit(load_config(restored['config']))
    assert objects['valid'] and objects['verifiedObjects'] == len(manifest['objects'])
    process = None
    try:
        with (destination / 'backend.log').open('wb') as log:
            process = subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar', str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
                '--server.port=8081', '--spring.config.import=file:' + restored['config'].replace('\\', '/')], cwd=ROOT / 'backend', stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            for _ in range(90):
                assert process.poll() is None, 'Inspect private restore log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            break
                except Exception:
                    time.sleep(.5)
            else:
                raise RuntimeError('Restored API startup timeout')
            result = subprocess.run([r'C:\Program Files\nodejs\node.exe', str(ROOT / 'tools/api-credentials-restore-verify.cjs')], cwd=ROOT, timeout=90, capture_output=True)
            if result.returncode:
                (destination / 'verify-error.log').write_bytes(result.stderr)
                raise RuntimeError('Restored API verification failed; inspect private log')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    assert sql(dev, queries[-1]) == dev_before
    checks = ['credential hashes, status, scope and library grants restored after actual mutation',
              'audit and complete document records restored', 'original object checksums verified',
              'active key can search, revoked key denied and narrowed scope still enforced after restart', 'development data unchanged']
    summary = {'date': datetime.date.today().isoformat(), 'schema': 'zhixu_security_test', 'credentialRows': len(before[0]), 'verifiedOriginals': len(manifest['objects']), 'passed': len(checks), 'failed': 0, 'checks': checks}
    (ROOT / 'docs/evidence/api-credentials-restore-summary.json').write_text(json.dumps(summary, indent=2), encoding='utf-8')
    print('API credentials restore: 5 checks passed, including real Bearer API verification.')


if __name__ == '__main__':
    main()
