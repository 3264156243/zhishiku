"""Actual classification/policy/acknowledgement/audit backup and restored-API verification in disposable MySQL."""
import importlib.util
import json
import socket
import subprocess
import time
import urllib.request
import uuid
from project_data import ROOT, audit, backup, load_config, sql

spec = importlib.util.spec_from_file_location('history_restore', ROOT / 'tools/restore-test.py')
restore_module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(restore_module)


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0, 'Stop isolated application first'
    queries = {
        'history': 'SELECT * FROM document_metadata_history ORDER BY document_id,id;',
        'metadata': 'SELECT * FROM document_metadata ORDER BY document_id;',
        'policy': 'SELECT * FROM library_reminder_policy ORDER BY library_id;',
        'ack': 'SELECT * FROM governance_todo_acknowledgement ORDER BY user_id,document_id,expires_at,stage;',
        'tags': 'SELECT * FROM library_tag ORDER BY id;',
        'folders': 'SELECT * FROM library_folder ORDER BY id;',
        'organization': 'SELECT id,folder_id FROM knowledge_document ORDER BY id;',
        'documentTags': 'SELECT * FROM document_tag ORDER BY document_id,tag_id;',
        'documents': 'SELECT id,version,SHA2(title,256),sha256,byte_size FROM knowledge_document ORDER BY id;',
        'audit': "SELECT id,actor,action,resource_type,resource_id,created_at FROM audit_event WHERE action IN ('DOCUMENT_METADATA_SAVED','DOCUMENT_VALIDITY_SAVED','DOCUMENT_ORGANIZED','LIBRARY_REMINDER_POLICY_SAVED','GOVERNANCE_TODO_ACKNOWLEDGED') ORDER BY id;"}
    before = {name: sql(config, query) for name, query in queries.items()}
    assert before['history'] and before['audit'] and before['policy'] and before['ack'], 'Run metadata history fixtures before restore'
    rows = int(sql(config, 'SELECT COUNT(*) FROM document_metadata_history;')[0][0])
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, queries['documents'])
    snapshot = ROOT / '.local/backups' / ('classification_policy_' + uuid.uuid4().hex)
    manifest = backup(config, snapshot)
    assert audit(config)['valid']
    sql(config, "START TRANSACTION; DELETE FROM document_metadata_history; UPDATE document_metadata SET source='restore-mutated',expires_at=NULL; UPDATE library_reminder_policy SET enabled=FALSE,advance_days=0,policy_version=99; DELETE FROM governance_todo_acknowledgement; UPDATE library_tag SET name='restore-mutated'; UPDATE library_folder SET name='restore-mutated'; DELETE FROM document_tag; UPDATE knowledge_document SET folder_id=NULL; DELETE FROM audit_event WHERE action IN ('DOCUMENT_METADATA_SAVED','DOCUMENT_VALIDITY_SAVED','DOCUMENT_ORGANIZED','LIBRARY_REMINDER_POLICY_SAVED','GOVERNANCE_TODO_ACKNOWLEDGED'); COMMIT;")
    assert sql(config, queries['history']) == []
    destination = ROOT / '.local/restore-drill' / ('classification_policy_' + uuid.uuid4().hex)
    restored = restore_module.restore(snapshot, config_path, destination)
    assert all(sql(config, query) == before[name] for name, query in queries.items())
    restored_audit = audit(load_config(restored['config']))
    assert restored_audit['valid'] and restored_audit['verifiedObjects'] == len(manifest['objects'])
    process = None
    try:
        with (destination / 'backend.log').open('wb') as log:
            process = subprocess.Popen([
                r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
                str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
                '--server.port=8081', '--spring.config.import=file:' + restored['config'].replace('\\', '/')],
                cwd=ROOT / 'backend', stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            for _ in range(90):
                assert process.poll() is None, 'Restored service exited; inspect private log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            break
                except Exception:
                    time.sleep(.5)
            else:
                raise RuntimeError('Restored service startup timeout')
            verified = subprocess.run([r'C:\Program Files\nodejs\node.exe', str(ROOT / 'tools/classification-policy-restore-verify.cjs'), restored['config']], cwd=ROOT, timeout=120, capture_output=True)
            if verified.returncode:
                # Detailed output may contain fixture data; keep it private.
                (destination / 'verify-error.log').write_bytes(verified.stderr)
                raise RuntimeError('Restored history API verification failed; inspect private restore log')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    assert sql(dev, queries['documents']) == dev_before
    checks = ['classification snapshots/current taxonomy/policy/acknowledgement/audit included in format-2 backup', 'actual destructive test mutation restored all history taxonomy policy acknowledgement fields and event IDs', 'restored original references and hashes verified', 'restored login APIs verified exact history policy acknowledgement and owner authorization', 'development data unchanged']
    result = {'date': '2026-11-14', 'schema': 'zhixu_security_test', 'historyRows': rows, 'passed': 5, 'failed': 0,
              'checks': [{'name': name, 'result': 'passed'} for name in checks],
              'scope': 'actual disposable database backup/mutation/restore and authenticated API verification; not production recovery targets'}
    (ROOT / 'docs/evidence/classification-policy-restore-summary.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Classification and reminder restore: 5 checks passed, including restored application API.')


if __name__ == '__main__':
    main()
