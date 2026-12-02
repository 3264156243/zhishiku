"""Replay V21 -> V22 over real note contribution fixtures, disposable MySQL only."""
import datetime
import json
import socket
import subprocess
import time
import urllib.request
from project_data import ROOT, load_config, sql


def main():
    config = load_config(ROOT / '.local/e2e.properties')
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['22']]
    new_tables = ['conversation_feedback_revision', 'conversation_feedback']
    assert all(sql(config, f'SELECT COUNT(*) FROM {table};') == [['0']] for table in new_tables)
    queries = [
        'SELECT id,library_id,title,version,sha256,byte_size,status,parse_state,SHA2(content,256) FROM knowledge_document ORDER BY id;',
        'SELECT * FROM personal_note ORDER BY id;', 'SELECT * FROM note_revision ORDER BY note_id,version;',
        'SELECT * FROM knowledge_conversation ORDER BY id;', 'SELECT * FROM conversation_turn ORDER BY id;',
        'SELECT * FROM note_library_submission ORDER BY document_id;',
        'SELECT * FROM document_provenance_library ORDER BY document_id,source_library_id;',
        'SELECT * FROM document_provenance_source ORDER BY document_id,source_document_id,dependency_kind;',
        'SELECT * FROM audit_event ORDER BY id;']
    before = [sql(config, q) for q in queries]
    assert all(before), 'Run note submission browser fixtures before migration replay'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = [sql(dev, q) for q in queries]
    sql(config, "DROP TABLE conversation_feedback_revision; DROP TABLE conversation_feedback; DELETE FROM flyway_schema_history WHERE version='22';", migration=True)
    process = None
    try:
        with (ROOT / '.local/migration-conversation-feedback.log').open('wb') as log:
            process = subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
                str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'), '--server.port=8081',
                '--spring.config.import=file:../.local/e2e.properties', '--knowledge.tasks.enabled=false'],
                cwd=ROOT / 'backend', stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            for _ in range(90):
                assert process.poll() is None, 'Inspect private migration log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            break
                except Exception:
                    time.sleep(.5)
            else:
                raise RuntimeError('Migration startup timeout')
            assert [sql(config, q) for q in queries] == before
            assert all(sql(config, f'SELECT COUNT(*) FROM {table};') == [['0']] for table in new_tables)
            assert sql(config, "SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema=DATABASE() AND table_name IN ('conversation_feedback','conversation_feedback_revision');") == [['2']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['22']]
            assert [sql(dev, q) for q in queries] == dev_before
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    checks = ['existing documents, private notes, conversations and audit preserved',
        'existing note contribution snapshots and transitive source constraints preserved',
        'new feedback tables empty and both cascade foreign keys present', 'Flyway reaches V22', 'development data unchanged']
    result = {'date': datetime.date.today().isoformat(), 'recordedAt': datetime.datetime.now().astimezone().isoformat(),
        'from': 21, 'to': 22, 'schema': 'zhixu_security_test', 'passed': len(checks), 'failed': 0, 'checks': checks}
    (ROOT / 'docs/evidence/migration-conversation-feedback.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('V21 to V22 migration: 5 checks passed; development data unchanged.')


if __name__ == '__main__':
    main()
