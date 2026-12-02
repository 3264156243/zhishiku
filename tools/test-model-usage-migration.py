"""Replay V25 to V26 against existing records in disposable MySQL only."""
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
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['26']]
    queries = [
        'SELECT id,version,content_revision,title,sha256,byte_size,status,SHA2(content,256) FROM knowledge_document ORDER BY id;',
        'SELECT * FROM personal_note ORDER BY id;',
        'SELECT * FROM knowledge_conversation ORDER BY id;',
        'SELECT * FROM conversation_turn ORDER BY id;',
        'SELECT * FROM model_prompt_template ORDER BY template_key;',
        'SELECT * FROM model_prompt_revision ORDER BY template_key,revision;',
        'SELECT * FROM model_configuration ORDER BY id;',
        'SELECT * FROM model_configuration_revision ORDER BY revision;',
        'SELECT * FROM audit_event ORDER BY id;']
    before = [sql(config, query) for query in queries]
    assert before[0] and before[3] and len(before[7]) >= 12, 'Run configuration browser samples first'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = [sql(dev, query) for query in queries]
    dev_version = sql(dev, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;')
    sql(config, "DROP TABLE model_call; DROP TABLE model_account_quota; DELETE FROM flyway_schema_history WHERE version='26';", migration=True)
    process = None
    try:
        with (ROOT / '.local/migration-model-usage.log').open('wb') as log:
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
            assert sql(config, 'SELECT COUNT(*) FROM model_call;') == [['0']]
            assert sql(config, 'SELECT COUNT(*) FROM model_account_quota;') == [['0']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['26']]
            assert [sql(dev, query) for query in queries] == dev_before
            assert sql(dev, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == dev_version
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    checks = ['existing documents, notes, conversations and complete turns preserved',
        'prompt and configuration drafts, published revisions and audit preserved',
        'no historical model usage inferred from legacy turns',
        'empty ledger and account quota tables created at V26', 'development data and schema unchanged']
    result = {'date': datetime.date.today().isoformat(), 'recordedAt': datetime.datetime.now().astimezone().isoformat(),
        'from': 25, 'to': 26, 'schema': 'zhixu_security_test', 'passed': len(checks), 'failed': 0, 'checks': checks}
    (ROOT / 'docs/evidence/migration-model-usage.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('V25 to V26 usage migration: 5 checks passed; development data unchanged.')


if __name__ == '__main__':
    main()
