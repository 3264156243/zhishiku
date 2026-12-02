"""Rebuild the derived V11/V12 index from a V10-shaped disposable test schema."""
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
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0, 'Stop isolated test service first'
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['12']], 'This historical V10/V12 drill requires a V12 test schema; no changes made'
    dev = load_config(ROOT / '.local/application.properties')
    snapshot = 'SELECT id,version,content_revision,SHA2(content,256),byte_size,status,parse_state FROM knowledge_document ORDER BY id;'
    dev_before = sql(dev, snapshot)
    before = sql(config, snapshot)
    published = sql(config, "SELECT id FROM knowledge_document WHERE status='PUBLISHED' AND parse_state='READY' ORDER BY id;")
    assert published, 'Run a test suite with published fixtures first'
    sample = int(published[-1][0])
    deleted = sql(config, f'SELECT deleted_at FROM knowledge_document WHERE id={sample};')[0][0]
    assert deleted == 'NULL', 'Fixture must initially be active'
    # Only derived search data and its two migration records are reset. Content is retained.
    sql(config, "DROP TABLE document_search_chunk; DELETE FROM flyway_schema_history WHERE version IN ('11','12');", migration=True)
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['10']]
    sql(config, f'UPDATE knowledge_document SET deleted_at=CURRENT_TIMESTAMP WHERE id={sample};')
    process = None
    try:
        with (ROOT / '.local/migration-search.log').open('wb') as log:
            process = subprocess.Popen([
                r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
                str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
                '--server.port=8081', '--spring.config.import=file:../.local/e2e.properties',
                '--knowledge.tasks.enabled=false'], cwd=ROOT / 'backend', stdout=log,
                stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            for _ in range(90):
                assert process.poll() is None, 'Migration service failed; inspect private log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            break
                except Exception:
                    time.sleep(.5)
            else:
                raise RuntimeError('Migration service readiness timed out')
            assert sql(config, snapshot) == before
            indexed = {row[0] for row in sql(config, 'SELECT DISTINCT document_id FROM document_search_chunk;')}
            assert {row[0] for row in published} <= indexed
            assert str(sample) in indexed
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['12']]
            assert sql(config, "SHOW INDEX FROM document_search_chunk WHERE Index_type='FULLTEXT';")
            assert dev_before == sql(dev, snapshot)
            checks = ['V10-shaped schema migrated to V12', 'Document IDs, versions, hashes and states preserved',
                      'Every published ready document backfilled including recycled fixture',
                      'Native MySQL FULLTEXT index exists', 'Development documents unchanged']
            output = {'date': '2026-11-14', 'database': config['_schema'], 'passed': len(checks), 'failed': 0,
                      'publishedFixtures': len(published), 'checks': checks,
                      'scope': 'Derived index reset and replay against disposable test data; not a production rollback procedure'}
            (ROOT / 'docs/evidence/migration-search.json').write_text(json.dumps(output, indent=2), encoding='utf-8')
            print(f'{len(checks)} V10 to V12 migration checks passed.')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
        sql(config, f'UPDATE knowledge_document SET deleted_at=NULL WHERE id={sample};')


if __name__ == '__main__':
    main()
