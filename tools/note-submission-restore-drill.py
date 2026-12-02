"""Actual note submission/provenance backup and restored-API verification in disposable MySQL."""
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
        'submissions': 'SELECT * FROM note_library_submission ORDER BY document_id;',
        'libraries': 'SELECT * FROM document_provenance_library ORDER BY document_id,source_library_id;',
        'sources': 'SELECT * FROM document_provenance_source ORDER BY document_id,source_document_id,dependency_kind;',
        'notes': 'SELECT * FROM personal_note ORDER BY id;',
        'revisions': 'SELECT * FROM document_revision ORDER BY document_id,revision_number;',
        'documents': 'SELECT id,version,SHA2(title,256),sha256,byte_size,SHA2(content,256),status FROM knowledge_document ORDER BY id;',
        'audit': 'SELECT * FROM audit_event ORDER BY id;'}
    before = {name: sql(config, query) for name, query in queries.items()}
    assert before['submissions'] and before['libraries'] and before['sources'] and before['notes'] and before['audit'], 'Run note submission fixtures before restore'
    rows = int(sql(config, 'SELECT COUNT(*) FROM note_library_submission;')[0][0])
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, queries['documents'])
    snapshot = ROOT / '.local/backups' / ('note_submission_' + uuid.uuid4().hex)
    manifest = backup(config, snapshot)
    assert audit(config)['valid']
    sql(config, "START TRANSACTION; DELETE FROM document_provenance_source; DELETE FROM document_provenance_library; DELETE FROM note_library_submission; UPDATE knowledge_document SET title='restore-mutated',content='mutated'; DELETE FROM document_revision; DELETE FROM audit_event; COMMIT;")
    assert sql(config, queries['submissions']) == []
    destination = ROOT / '.local/restore-drill' / ('note_submission_' + uuid.uuid4().hex)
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
            verified = subprocess.run([r'C:\Program Files\nodejs\node.exe', str(ROOT / 'tools/note-submission-restore-verify.cjs'), restored['config']], cwd=ROOT, timeout=120, capture_output=True)
            if verified.returncode:
                # Detailed output may contain fixture data; keep it private.
                (destination / 'verify-error.log').write_bytes(verified.stderr)
                raise RuntimeError('Restored note submission API verification failed; inspect private restore log')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    assert sql(dev, queries['documents']) == dev_before
    checks = ['submission/dependencies/notes/documents/revisions/audit included in a consistent format-2 snapshot', 'actual deletion and mutation restored all saved fields and event IDs', 'restored original references and hashes verified', 'restored application login, submission snapshots and revoked-source read/search/download policy verified', 'development data unchanged']
    result = {'date': '2026-11-15', 'schema': 'zhixu_security_test', 'submissionRows': rows, 'passed': 5, 'failed': 0,
              'checks': [{'name': name, 'result': 'passed'} for name in checks],
              'scope': 'actual disposable database backup/mutation/restore and authenticated API verification; not production recovery targets'}
    (ROOT / 'docs/evidence/note-submission-restore-summary.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Note submission restore: 5 checks passed, including restored application API.')


if __name__ == '__main__':
    main()
