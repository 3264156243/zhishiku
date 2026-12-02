"""Replay V22 -> V23 over real feedback fixtures, disposable MySQL only."""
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
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['23']]
    queries = [
        'SELECT id,library_id,title,version,sha256,byte_size,status,parse_state,SHA2(content,256) FROM knowledge_document ORDER BY id;',
        'SELECT * FROM personal_note ORDER BY id;', 'SELECT * FROM note_revision ORDER BY note_id,version;',
        'SELECT * FROM knowledge_conversation ORDER BY id;',
        'SELECT id,conversation_id,request_key,question,answer,engine,strategy,evidence_json,created_at FROM conversation_turn ORDER BY id;',
        'SELECT * FROM conversation_feedback ORDER BY turn_id;',
        'SELECT * FROM conversation_feedback_revision ORDER BY turn_id,version;',
        'SELECT * FROM audit_event ORDER BY id;']
    before = [sql(config, q) for q in queries]
    assert before[0] and before[4] and before[5] and before[6], 'Run feedback browser fixtures before migration replay'
    assert sql(config, 'SELECT COUNT(*) FROM conversation_turn WHERE retry_of_turn_id IS NOT NULL;') == [['0']]
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = [sql(dev, q) for q in queries]
    sql(config, "DROP INDEX idx_turn_retry ON conversation_turn; ALTER TABLE conversation_turn DROP COLUMN matched_at_retrieval, DROP COLUMN retry_of_turn_id; DELETE FROM flyway_schema_history WHERE version='23';", migration=True)
    process = None
    try:
        with (ROOT / '.local/migration-conversation-evidence.log').open('wb') as log:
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
            assert sql(config, 'SELECT COUNT(*) FROM conversation_turn WHERE matched_at_retrieval IS NOT NULL OR retry_of_turn_id IS NOT NULL;') == [['0']]
            assert sql(config, "SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='conversation_turn' AND index_name='idx_turn_retry';") == [['1']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['23']]
            assert [sql(dev, q) for q in queries] == dev_before
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    checks = ['existing documents, private notes and conversations preserved',
        'feedback current values, history and audit preserved',
        'legacy totals and retry parents stay unknown rather than fabricated',
        'retry index installed and Flyway reaches V23', 'development data unchanged']
    result = {'date': datetime.date.today().isoformat(), 'recordedAt': datetime.datetime.now().astimezone().isoformat(),
        'from': 22, 'to': 23, 'schema': 'zhixu_security_test', 'passed': len(checks), 'failed': 0, 'checks': checks}
    (ROOT / 'docs/evidence/migration-conversation-evidence.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('V22 to V23 migration: 5 checks passed; development data unchanged.')


if __name__ == '__main__':
    main()
