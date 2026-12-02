"""Replay V24 to V25 against existing prompt/conversation samples in disposable MySQL."""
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
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['25']]
    assert sql(config, 'SELECT COUNT(*) FROM model_configuration_revision;') == [['0']]
    queries = [
        'SELECT id,version,content_revision,title,sha256,byte_size,status,SHA2(content,256) FROM knowledge_document ORDER BY id;',
        'SELECT * FROM personal_note ORDER BY id;', 'SELECT * FROM knowledge_conversation ORDER BY id;',
        'SELECT id,conversation_id,request_key,question,answer,engine,strategy,evidence_json,created_at,matched_at_retrieval,retry_of_turn_id,prompt_source,prompt_revision,prompt_fingerprint FROM conversation_turn ORDER BY id;',
        'SELECT * FROM model_prompt_template ORDER BY template_key;',
        'SELECT * FROM model_prompt_revision ORDER BY template_key,revision;',
        'SELECT * FROM audit_event ORDER BY id;']
    before = [sql(config, query) for query in queries]
    assert before[0] and before[3] and before[5], 'Create prompt browser fixtures first'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = [sql(dev, query) for query in queries]
    sql(config, "ALTER TABLE model_configuration DROP FOREIGN KEY fk_model_configuration_revision; DROP TABLE model_configuration_revision; DROP TABLE model_configuration; ALTER TABLE conversation_turn DROP COLUMN configuration_source,DROP COLUMN configuration_revision,DROP COLUMN configuration_fingerprint,DROP COLUMN retrieval_top_k,DROP COLUMN retrieval_mode,DROP COLUMN context_budget; DELETE FROM flyway_schema_history WHERE version='25';", migration=True)
    process = None
    try:
        with (ROOT / '.local/migration-model-configuration.log').open('wb') as log:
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
            assert sql(config, 'SELECT COUNT(*) FROM conversation_turn WHERE configuration_source IS NOT NULL OR configuration_revision IS NOT NULL OR configuration_fingerprint IS NOT NULL OR retrieval_top_k IS NOT NULL OR retrieval_mode IS NOT NULL OR context_budget IS NOT NULL;') == [['0']]
            assert sql(config, "SELECT version,top_k,search_mode,context_budget,COALESCE(published_revision,0) FROM model_configuration;") == [['0','3','fulltext','16000','0']]
            assert sql(config, 'SELECT COUNT(*) FROM model_configuration_revision;') == [['0']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['25']]
            assert [sql(dev, query) for query in queries] == dev_before
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    checks = ['existing documents, notes and conversations preserved',
        'prompt drafts, published history, turn prompt bindings and audit preserved',
        'legacy configuration records remain unknown',
        'unpublished configuration and empty history created at V25', 'development data unchanged']
    result = {'date': '2026-11-15', 'recordedAt': datetime.datetime.now().astimezone().isoformat(),
        'from': 24, 'to': 25, 'schema': 'zhixu_security_test', 'passed': len(checks), 'failed': 0, 'checks': checks}
    (ROOT / 'docs/evidence/migration-model-configuration.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('V24 to V25 configuration migration: 5 checks passed; development data unchanged.')


if __name__ == '__main__':
    main()
