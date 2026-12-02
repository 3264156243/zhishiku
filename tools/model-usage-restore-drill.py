"""Actually mutate and restore model usage and quota records in disposable MySQL."""
import datetime
import importlib.util
import json
import socket
import subprocess
import time
import urllib.request
import uuid
from project_data import ROOT, audit, backup, load_config, sql

spec = importlib.util.spec_from_file_location('usage_restore', ROOT / 'tools/restore-test.py')
restore_module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(restore_module)


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0
    queries = {
        'calls': 'SELECT * FROM model_call ORDER BY id;',
        'quotas': 'SELECT * FROM model_account_quota ORDER BY user_id;',
        'turns': 'SELECT * FROM conversation_turn ORDER BY id;',
        'conversations': 'SELECT * FROM knowledge_conversation ORDER BY id;',
        'documents': 'SELECT id,version,content_revision,SHA2(title,256),sha256,byte_size,SHA2(content,256),status FROM knowledge_document ORDER BY id;',
        'audit': 'SELECT * FROM audit_event ORDER BY id;'}
    before = {name: sql(config, query) for name, query in queries.items()}
    assert len(before['calls']) >= 13 and before['quotas'] and before['turns'], 'Run usage browser fixtures first'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, queries['documents'])
    snapshot = ROOT / '.local/backups' / ('model_usage_' + uuid.uuid4().hex)
    manifest = backup(config, snapshot)
    assert audit(config)['valid']
    sql(config, "START TRANSACTION; UPDATE model_call SET state='FAILED',finished_at=CURRENT_TIMESTAMP(6); UPDATE model_account_quota SET monthly_tokens=1,max_concurrent=1,version=version+9; DELETE FROM audit_event; COMMIT;")
    assert sql(config, queries['calls']) != before['calls']
    assert sql(config, queries['quotas']) != before['quotas']
    destination = ROOT / '.local/restore-drill' / ('model_usage_' + uuid.uuid4().hex)
    restored = restore_module.restore(snapshot, config_path, destination)
    assert all(sql(config, query) == before[name] for name, query in queries.items())
    verified_objects = audit(load_config(restored['config']))
    assert verified_objects['valid'] and verified_objects['verifiedObjects'] == len(manifest['objects'])
    process = None
    try:
        with (destination / 'backend.log').open('wb') as log:
            process = subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
                str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'), '--server.port=8081',
                '--spring.config.import=file:' + restored['config'].replace('\\', '/')], cwd=ROOT / 'backend',
                stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            for _ in range(90):
                assert process.poll() is None, 'Inspect private restore log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            break
                except Exception:
                    time.sleep(.5)
            else:
                raise RuntimeError('Restored service startup timeout')
            verified = subprocess.run([r'C:\Program Files\nodejs\node.exe',
                str(ROOT / 'tools/model-usage-restore-verify.cjs'), restored['config']],
                cwd=ROOT, timeout=120, capture_output=True)
            if verified.returncode:
                (destination / 'verify-error.log').write_bytes(verified.stderr)
                raise RuntimeError('Restored usage API verification failed; inspect private restore log')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    assert sql(dev, queries['documents']) == dev_before
    checks = ['snapshot contains ledger, account quotas and conversation bindings',
        'actual ledger and quota mutation plus audit deletion restored every saved field',
        'original object integrity verified',
        'authenticated administrator and member APIs preserve usage, quota and private conversations',
        'development data unchanged']
    result = {'date': datetime.date.today().isoformat(), 'schema': 'zhixu_security_test', 'passed': len(checks), 'failed': 0,
        'callRows': len(before['calls']), 'verifiedOriginals': len(manifest['objects']),
        'checks': [{'name': name, 'result': 'passed'} for name in checks],
        'scope': 'actual disposable database mutation, backup restore and authenticated API verification'}
    (ROOT / 'docs/evidence/model-usage-restore-summary.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Model usage restore: 5 checks passed, including administrator/member API verification.')


if __name__ == '__main__':
    main()
