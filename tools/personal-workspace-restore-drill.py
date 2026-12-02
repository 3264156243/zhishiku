"""Actual history/metadata/audit backup and restored-API verification in disposable MySQL."""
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
        'history': 'SELECT * FROM personal_search_history ORDER BY id;',
        'favorites': 'SELECT * FROM personal_document_favorite ORDER BY user_id,document_id;',
        'notes': 'SELECT * FROM personal_note ORDER BY id;',
        'revisions': 'SELECT * FROM note_revision ORDER BY note_id,version;',
        'documents': 'SELECT id,version,SHA2(title,256),sha256,byte_size FROM knowledge_document ORDER BY id;',
        'audit': "SELECT * FROM audit_event WHERE action IN ('SEARCH_HISTORY_RECORDED','DOCUMENT_FAVORITED','NOTE_MARKDOWN_EXPORTED') ORDER BY id;"}
    before = {name: sql(config, query) for name, query in queries.items()}
    assert before['history'] and before['audit'], 'Run metadata history fixtures before restore'
    rows = int(sql(config, 'SELECT COUNT(*) FROM personal_search_history;')[0][0])
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, queries['documents'])
    snapshot = ROOT / '.local/backups' / ('personal_workspace_' + uuid.uuid4().hex)
    manifest = backup(config, snapshot)
    assert audit(config)['valid']
    sql(config, "START TRANSACTION; DELETE FROM personal_search_history; DELETE FROM personal_document_favorite; UPDATE personal_note SET title='restore-mutated',content='mutated'; DELETE FROM audit_event WHERE action IN ('SEARCH_HISTORY_RECORDED','DOCUMENT_FAVORITED','NOTE_MARKDOWN_EXPORTED'); COMMIT;")
    assert sql(config, queries['history']) == []
    destination = ROOT / '.local/restore-drill' / ('personal_workspace_' + uuid.uuid4().hex)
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
            verified = subprocess.run([r'C:\Program Files\nodejs\node.exe', str(ROOT / 'tools/personal-workspace-restore-verify.cjs'), restored['config']], cwd=ROOT, timeout=120, capture_output=True)
            if verified.returncode:
                # Detailed output may contain fixture data; keep it private.
                (destination / 'verify-error.log').write_bytes(verified.stderr)
                raise RuntimeError('Restored history API verification failed; inspect private restore log')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    assert sql(dev, queries['documents']) == dev_before
    checks = ['personal history/favorites/notes/revisions/audit included in a consistent format-2 snapshot', 'actual deletion and mutation restored all saved fields and event IDs', 'restored original references and hashes verified', 'restored application login, personal workspace and note export authorization verified', 'development data unchanged']
    result = {'date': '2026-11-14', 'schema': 'zhixu_security_test', 'historyRows': rows, 'passed': 5, 'failed': 0,
              'checks': [{'name': name, 'result': 'passed'} for name in checks],
              'scope': 'actual disposable database backup/mutation/restore and authenticated API verification; not production recovery targets'}
    (ROOT / 'docs/evidence/personal-workspace-restore-summary.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Personal workspace restore: 5 checks passed, including restored application API.')


if __name__ == '__main__':
    main()
