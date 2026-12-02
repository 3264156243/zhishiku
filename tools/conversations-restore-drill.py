"""Actual conversation/message/audit backup and restored-API verification in disposable MySQL."""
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
        'conversations': 'SELECT * FROM knowledge_conversation ORDER BY id;',
        'turns': 'SELECT * FROM conversation_turn ORDER BY id;',
        'documents': 'SELECT id,version,SHA2(title,256),sha256,byte_size FROM knowledge_document ORDER BY id;',
        'audit': "SELECT * FROM audit_event WHERE action LIKE 'CONVERSATION_%' ORDER BY id;"}
    before = {name: sql(config, query) for name, query in queries.items()}
    assert before['conversations'] and before['turns'] and before['audit'], 'Run conversation fixtures before restore'
    rows = int(sql(config, 'SELECT COUNT(*) FROM conversation_turn;')[0][0])
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, queries['documents'])
    snapshot = ROOT / '.local/backups' / ('conversations_' + uuid.uuid4().hex)
    manifest = backup(config, snapshot)
    assert audit(config)['valid']
    sql(config, "START TRANSACTION; DELETE FROM conversation_turn; UPDATE knowledge_conversation SET title='restore-mutated',version=version+1; DELETE FROM audit_event WHERE action LIKE 'CONVERSATION_%'; COMMIT;")
    assert sql(config, queries['turns']) == []
    destination = ROOT / '.local/restore-drill' / ('conversations_' + uuid.uuid4().hex)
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
            verified = subprocess.run([r'C:\Program Files\nodejs\node.exe', str(ROOT / 'tools/conversations-restore-verify.cjs'), restored['config']], cwd=ROOT, timeout=120, capture_output=True)
            if verified.returncode:
                # Detailed output may contain fixture data; keep it private.
                (destination / 'verify-error.log').write_bytes(verified.stderr)
                raise RuntimeError('Restored conversation API verification failed; inspect private restore log')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    assert sql(dev, queries['documents']) == dev_before
    checks = ['conversations/messages/source snapshots/audit included in a consistent format-2 snapshot', 'actual deletion and mutation restored all saved fields and event IDs', 'restored original references and hashes verified', 'restored application login, conversation and redacted export authorization verified', 'development data unchanged']
    result = {'date': '2026-11-14', 'schema': 'zhixu_security_test', 'turnRows': rows, 'passed': 5, 'failed': 0,
              'checks': [{'name': name, 'result': 'passed'} for name in checks],
              'scope': 'actual disposable database backup/mutation/restore and authenticated API verification; not production recovery targets'}
    (ROOT / 'docs/evidence/conversations-restore-summary.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Conversation restore: 5 checks passed, including restored application API.')


if __name__ == '__main__':
    main()
