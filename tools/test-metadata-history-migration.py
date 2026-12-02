"""Replay V15 only in the disposable database; never discard business history."""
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
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['15']], 'Exact V15 disposable schema required'
    snapshot = 'SELECT d.id,d.version,d.title,d.sha256,d.byte_size,d.status,d.parse_state,m.source,m.attribution,m.effective_from,m.expires_at,m.replacement_document_id,m.updated_at FROM knowledge_document d LEFT JOIN document_metadata m ON m.document_id=d.id ORDER BY d.id;'
    before = sql(config, snapshot)
    assert before, 'Create disposable fixtures before migration replay'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, snapshot)
    count = int(sql(config, 'SELECT COUNT(*) FROM knowledge_document;')[0][0])
    # Explicitly discard history ONLY in a dedicated test schema to replay its creation.
    sql(config, "DROP TABLE document_metadata_history; DELETE FROM flyway_schema_history WHERE version='15';", migration=True)
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['14']]
    migration_start = float(sql(config, 'SELECT UNIX_TIMESTAMP(CURRENT_TIMESTAMP(6));')[0][0])
    process = None
    try:
        with (ROOT / '.local/migration-metadata-history.log').open('wb') as log:
            process = subprocess.Popen([
                r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
                str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
                '--server.port=8081', '--spring.config.import=file:../.local/e2e.properties',
                '--knowledge.tasks.enabled=false'], cwd=ROOT / 'backend', stdout=log,
                stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            for _ in range(90):
                assert process.poll() is None, 'Migration failed; inspect private log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            break
                except Exception:
                    time.sleep(.5)
            else:
                raise RuntimeError('Migration readiness timed out')
            assert sql(config, snapshot) == before
            assert sql(config, 'SELECT COUNT(*) FROM document_metadata_history;') == [[str(count)]]
            assert sql(config, "SELECT COUNT(*) FROM document_metadata_history WHERE kind<>'UPGRADE_BASELINE' OR actor_user_id IS NOT NULL OR actor_name IS NOT NULL OR before_document_version IS NOT NULL;") == [['0']]
            assert sql(config, "SELECT COUNT(*) FROM document_metadata_history h JOIN knowledge_document d ON d.id=h.document_id LEFT JOIN document_metadata m ON m.document_id=d.id WHERE NOT(h.after_title<=>d.title) OR NOT(h.after_source<=>COALESCE(m.source,'')) OR NOT(h.after_attribution<=>COALESCE(m.attribution,'')) OR NOT(h.after_effective_from<=>m.effective_from) OR NOT(h.after_expires_at<=>m.expires_at) OR NOT(h.after_replacement_document_id<=>m.replacement_document_id) OR h.after_document_version<>d.version;") == [['0']]
            recorded = sql(config, 'SELECT MIN(UNIX_TIMESTAMP(recorded_at)),MAX(UNIX_TIMESTAMP(recorded_at)),UNIX_TIMESTAMP(CURRENT_TIMESTAMP(6)) FROM document_metadata_history;')[0]
            assert migration_start <= float(recorded[0]) <= float(recorded[1]) <= float(recorded[2])
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['15']]
            assert sql(dev, snapshot) == dev_before
            checks = ['documents and current metadata unchanged', 'one baseline per existing document', 'unknown actor and absent pre-upgrade history honestly represented', 'all baseline fields match current observations', 'baseline timestamp is migration time and V15 recorded', 'development data unchanged']
            result = {'date': '2026-11-14', 'schema': 'zhixu_security_test', 'from': 14, 'to': 15, 'documents': count,
                      'passed': len(checks), 'failed': 0, 'checks': [{'name': name, 'result': 'passed'} for name in checks]}
            (ROOT / 'docs/evidence/migration-metadata-history.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
            print('V14 to V15 migration: 6 checks passed; development data unchanged.')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)


if __name__ == '__main__':
    main()
