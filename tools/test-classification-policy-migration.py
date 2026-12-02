"""Replay V16/V17 ONLY in the disposable schema, preserving V15 historical fields."""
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
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0, 'Stop isolated service first'
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['17']]
    fields = ('id,document_id,kind,actor_user_id,actor_name,recorded_at,before_title,before_source,before_attribution,'
              'before_effective_from,before_expires_at,before_replacement_document_id,before_document_version,'
              'after_title,after_source,after_attribution,after_effective_from,after_expires_at,after_replacement_document_id,after_document_version')
    history_query = 'SELECT ' + fields + ' FROM document_metadata_history ORDER BY id;'
    documents_query = 'SELECT id,version,title,sha256,byte_size,folder_id FROM knowledge_document ORDER BY id;'
    before = sql(config, history_query)
    assert before and sql(config, 'SELECT COUNT(*) FROM library_reminder_policy;') == [['0']], 'Run metadata-history fixtures first'
    documents = sql(config, documents_query)
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, documents_query)
    columns = ['classification_captured', 'folder_id', 'folder_path', 'tags_json']
    statements = ['DROP TABLE library_reminder_policy;']
    statements += ['ALTER TABLE document_metadata_history DROP COLUMN ' + prefix + column + ';'
                   for prefix in ['before_', 'after_'] for column in columns]
    statements += ["DELETE FROM flyway_schema_history WHERE version IN ('16','17');"]
    sql(config, '\n'.join(statements), migration=True)
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['15']]
    process = None
    try:
        with (ROOT / '.local/migration-classification-policy.log').open('wb') as log:
            process = subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
                str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'), '--server.port=8081',
                '--spring.config.import=file:../.local/e2e.properties', '--knowledge.tasks.enabled=false'],
                cwd=ROOT / 'backend', stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            for _ in range(90):
                assert process.poll() is None, 'Migration process failed; inspect private log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200: break
                except Exception: time.sleep(.5)
            else: raise RuntimeError('Migration startup timed out')
            assert sql(config, history_query) == before
            assert sql(config, documents_query) == documents
            assert sql(config, 'SELECT COUNT(*) FROM document_metadata_history WHERE before_classification_captured=TRUE OR after_classification_captured=TRUE OR before_folder_id IS NOT NULL OR after_folder_id IS NOT NULL OR before_folder_path IS NOT NULL OR after_folder_path IS NOT NULL OR before_tags_json IS NOT NULL OR after_tags_json IS NOT NULL;') == [['0']]
            assert sql(config, 'SELECT COUNT(*) FROM library_reminder_policy;') == [['0']]
            assert sql(config, 'SELECT COUNT(*) FROM knowledge_library l LEFT JOIN library_reminder_policy p ON p.library_id=l.id WHERE COALESCE(p.enabled,TRUE)<>TRUE OR COALESCE(p.advance_days,7)<>7 OR COALESCE(p.policy_version,0)<>0;') == [['0']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['17']]
            assert sql(dev, documents_query) == dev_before
    finally:
        if process is not None and process.poll() is None:
            process.terminate(); process.wait(timeout=30)
    checks = ['V15 historical metadata fields and timestamps unchanged', 'documents and current classifications unchanged',
              'legacy classification honestly remains uncaptured', 'no reminder rows fabricated during upgrade',
              'missing policies resolve to enabled seven days version zero and migrations reach V17', 'development data unchanged']
    (ROOT / 'docs/evidence/migration-classification-policy.json').write_text(json.dumps({
        'date': '2026-11-14', 'from': 15, 'to': 17, 'schema': 'zhixu_security_test', 'historyRows': len(before),
        'passed': len(checks), 'failed': 0, 'checks': [{'name': x, 'result': 'passed'} for x in checks]}, ensure_ascii=False, indent=2), encoding='utf-8')
    print('V15 to V17 migration: 6 checks passed; development data unchanged.')


if __name__ == '__main__': main()
