"""Replay V14 only on the disposable test schema; never run on business data."""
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
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['14']], 'Exact V14 disposable schema required'
    snapshot = 'SELECT d.id,d.version,d.title,d.sha256,d.byte_size,d.status,d.parse_state,dm.source,dm.attribution,dm.effective_from,dm.expires_at,dm.replacement_document_id,dm.updated_at FROM knowledge_document d LEFT JOIN document_metadata dm ON dm.document_id=d.id ORDER BY d.id;'
    before = sql(config, snapshot)
    assert before, 'Create disposable fixtures before migration replay'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, snapshot)
    # Acknowledgements are deliberately discarded ONLY in the disposable schema.
    # Keep all V13 documents and metadata, including non-neutral validity fields.
    sql(config, "DROP TABLE governance_todo_acknowledgement; DROP INDEX idx_metadata_expiry ON document_metadata; DELETE FROM flyway_schema_history WHERE version='14';", migration=True)
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['13']]
    process = None
    try:
        with (ROOT / '.local/migration-governance.log').open('wb') as log:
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
            assert sql(config, 'SELECT COUNT(*) FROM governance_todo_acknowledgement;') == [['0']]
            assert sql(config, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='document_metadata' AND index_name='idx_metadata_expiry';") == [['1']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['14']]
            assert sql(dev, snapshot) == dev_before
            checks = ['V13 documents and non-neutral metadata unchanged', 'V14 acknowledgement table created empty', 'expiry index created', 'V14 migration recorded', 'development data unchanged']
            output = {'date': '2026-11-14', 'schema': 'zhixu_security_test', 'from': 13, 'to': 14,
                      'passed': len(checks), 'failed': 0, 'documents': len(before),
                      'checks': [{'name': name, 'result': 'passed'} for name in checks]}
            (ROOT / 'docs/evidence/migration-governance.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
            print('V13 to V14 migration: 5 checks passed; development data unchanged.')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)


if __name__ == '__main__':
    main()
