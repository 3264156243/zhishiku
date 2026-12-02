"""Replay V23 to V24 only in the disposable schema using existing conversation data."""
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
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['24']]
    assert sql(config, 'SELECT COUNT(*) FROM model_prompt_revision;') == [['0']], 'Use ordinary conversation fixtures before migration replay'
    queries = [
        'SELECT id,version,content_revision,title,sha256,byte_size,status,SHA2(content,256) FROM knowledge_document ORDER BY id;',
        'SELECT * FROM personal_note ORDER BY id;', 'SELECT * FROM knowledge_conversation ORDER BY id;',
        'SELECT id,conversation_id,request_key,question,answer,engine,strategy,evidence_json,created_at,matched_at_retrieval,retry_of_turn_id FROM conversation_turn ORDER BY id;',
        'SELECT * FROM conversation_feedback ORDER BY turn_id;',
        'SELECT * FROM conversation_feedback_revision ORDER BY turn_id,version;',
        'SELECT * FROM audit_event ORDER BY id;']
    before = [sql(config, query) for query in queries]
    assert before[0] and before[3], 'Create conversation fixtures first'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = [sql(dev, query) for query in queries]
    sql(config, "ALTER TABLE model_prompt_template DROP FOREIGN KEY fk_prompt_published_revision; DROP TABLE model_prompt_revision; DROP TABLE model_prompt_template; ALTER TABLE conversation_turn DROP COLUMN prompt_source, DROP COLUMN prompt_revision, DROP COLUMN prompt_fingerprint; DELETE FROM flyway_schema_history WHERE version='24';", migration=True)
    process = None
    try:
        with (ROOT / '.local/migration-prompt-templates.log').open('wb') as log:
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
            assert [sql(config, query) for query in queries] == before
            assert sql(config, 'SELECT COUNT(*) FROM conversation_turn WHERE prompt_source IS NOT NULL OR prompt_revision IS NOT NULL OR prompt_fingerprint IS NOT NULL;') == [['0']]
            assert sql(config, "SELECT template_key,version,LENGTH(system_prompt),LENGTH(business_prompt),COALESCE(published_revision,0) FROM model_prompt_template ORDER BY template_key;") == [['QA','0','0','0','0'],['WRITING','0','0','0','0']]
            assert sql(config, 'SELECT COUNT(*) FROM model_prompt_revision;') == [['0']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['24']]
            assert [sql(dev, query) for query in queries] == dev_before
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    checks = ['existing documents, notes, conversations, evidence and retry lineage preserved',
        'feedback values, history and audit preserved', 'legacy prompt records remain unknown',
        'two empty unpublished scenarios and immutable-history tables created at V24', 'development data unchanged']
    result = {'date': '2026-11-15', 'recordedAt': datetime.datetime.now().astimezone().isoformat(),
        'from': 23, 'to': 24, 'schema': 'zhixu_security_test', 'passed': len(checks), 'failed': 0, 'checks': checks}
    (ROOT / 'docs/evidence/migration-prompt-templates.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('V23 to V24 prompt migration: 5 checks passed; development data unchanged.')


if __name__ == '__main__':
    main()
