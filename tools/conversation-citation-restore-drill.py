"""Restore citation snapshots and source positions in disposable MySQL, then verify logged-in APIs."""
import importlib.util
import json
import socket
import subprocess
import time
import urllib.request
import uuid
from project_data import ROOT, audit, backup, load_config, sql

spec = importlib.util.spec_from_file_location('citation_restore', ROOT / 'tools/restore-test.py')
restore_module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(restore_module)


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0, 'Stop isolated application first'
    queries = {
        'turns': 'SELECT * FROM conversation_turn ORDER BY id;',
        'conversations': 'SELECT * FROM knowledge_conversation ORDER BY id;',
        'documents': 'SELECT id,version,content_revision,SHA2(title,256),sha256,byte_size,SHA2(content,256),SHA2(locations_json,256),status FROM knowledge_document ORDER BY id;',
        'text_chunks': 'SELECT document_id,content_kind,chunk_number,SHA2(content,256) FROM document_text_chunk ORDER BY document_id,content_kind,chunk_number;',
        'revisions': 'SELECT * FROM document_revision ORDER BY document_id,revision_number;',
        'notes': 'SELECT * FROM personal_note ORDER BY id;',
        'feedback': 'SELECT * FROM conversation_feedback ORDER BY turn_id;',
        'audit': 'SELECT * FROM audit_event ORDER BY id;'}
    before = {name: sql(config, query) for name, query in queries.items()}
    assert before['turns'] and before['documents'] and before['audit'], 'Run citation browser fixtures first'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = {name: sql(dev, query) for name, query in queries.items()}
    snapshot = ROOT / '.local/backups' / ('conversation_citation_' + uuid.uuid4().hex)
    manifest = backup(config, snapshot)
    assert audit(config)['valid']
    sql(config, "START TRANSACTION; UPDATE conversation_turn SET answer='restore-mutated',evidence_json='[]'; UPDATE knowledge_document SET locations_json='[]'; DELETE FROM document_text_chunk WHERE content_kind='LOCATIONS'; DELETE FROM audit_event; COMMIT;")
    assert sql(config, queries['turns']) != before['turns']
    assert sql(config, queries['documents']) != before['documents']
    destination = ROOT / '.local/restore-drill' / ('conversation_citation_' + uuid.uuid4().hex)
    restored = restore_module.restore(snapshot, config_path, destination)
    assert all(sql(config, query) == before[name] for name, query in queries.items())
    verified_objects = audit(load_config(restored['config']))
    assert verified_objects['valid'] and verified_objects['verifiedObjects'] == len(manifest['objects'])
    process = None
    try:
        with (destination / 'backend.log').open('wb') as log:
            process = subprocess.Popen([
                r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
                str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
                '--server.port=8081', '--spring.config.import=file:' + restored['config'].replace('\\', '/')],
                cwd=ROOT / 'backend', stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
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
                str(ROOT / 'tools/conversation-citation-restore-verify.cjs'), restored['config']],
                cwd=ROOT, timeout=120, capture_output=True)
            if verified.returncode:
                (destination / 'verify-error.log').write_bytes(verified.stderr)
                raise RuntimeError('Restored citation API verification failed; inspect private restore log')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    assert {name: sql(dev, query) for name, query in queries.items()} == dev_before
    checks = ['consistent snapshot includes source locations and citation JSON',
        'actual citation/source mutation and audit deletion restored every saved field',
        'restored original object hashes verified',
        'authenticated source positioning, exact excerpts, historical details and restricted exports verified',
        'development data unchanged']
    result = {'date': '2026-11-15', 'schema': 'zhixu_security_test', 'passed': len(checks), 'failed': 0,
        'verifiedOriginals': len(manifest['objects']), 'checks': [{'name': name, 'result': 'passed'} for name in checks],
        'scope': 'actual disposable database mutation, backup restore and logged-in API verification'}
    (ROOT / 'docs/evidence/conversation-citation-restore-summary.json').write_text(
        json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Conversation citation restore: 5 checks passed, including restored source-position APIs.')


if __name__ == '__main__':
    main()
