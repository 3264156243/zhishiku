"""Replay V26 -> V27 on disposable MySQL, then restore its original fixtures."""
import datetime
import importlib.util
import json
import socket
import subprocess
import time
import urllib.request
import uuid
from project_data import ROOT, backup, load_config, sql


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['27']]
    queries = ['SELECT * FROM knowledge_document ORDER BY id;', 'SELECT * FROM library_member ORDER BY library_id,user_id;',
               'SELECT * FROM personal_note ORDER BY id;', 'SELECT * FROM conversation_turn ORDER BY id;',
               'SELECT * FROM model_call ORDER BY id;', 'SELECT * FROM model_account_quota ORDER BY user_id;',
               'SELECT * FROM audit_event ORDER BY id;', 'SELECT * FROM app_user ORDER BY id;']
    before = [sql(config, query) for query in queries]
    assert all(before), 'Browser fixtures must include documents, notes, conversation turns, usage and quota'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = [sql(dev, query) for query in queries]
    dev_version = sql(dev, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;')
    snapshot = ROOT / '.local/backups' / ('api_migration_' + uuid.uuid4().hex)
    backup(config, snapshot)
    sql(config, "DROP TABLE api_credential_scope; DROP TABLE api_credential_library; DROP TABLE api_credential; DELETE FROM flyway_schema_history WHERE version='27';", migration=True)
    process = None
    try:
        with (ROOT / '.local/migration-api-credentials.log').open('wb') as log:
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
            for table in ['api_credential', 'api_credential_scope', 'api_credential_library']:
                assert sql(config, 'SELECT COUNT(*) FROM ' + table + ';') == [['0']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['27']]
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    assert [sql(dev, query) for query in queries] == dev_before
    assert sql(dev, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == dev_version
    spec = importlib.util.spec_from_file_location('api_restore', ROOT / 'tools/restore-test.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    module.restore(snapshot, config_path, ROOT / '.local/restore-drill' / ('api_migration_' + uuid.uuid4().hex))
    checks = ['existing documents, members, accounts and audit preserved',
              'notes, turns, model ledger and quota preserved', 'V27 creates empty credential and grant tables',
              'development data and schema unchanged', 'original disposable fixtures restored after migration replay']
    result = {'date': datetime.date.today().isoformat(), 'from': 26, 'to': 27, 'schema': 'zhixu_security_test', 'passed': len(checks), 'failed': 0, 'checks': checks}
    (ROOT / 'docs/evidence/migration-api-credentials.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    print('V26 -> V27 API credential migration: 5 checks passed.')


if __name__ == '__main__':
    main()
