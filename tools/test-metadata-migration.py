"""Replay V13 from a V12-shaped disposable database. Never use on business data."""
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
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['13']], 'V13 disposable schema required'
    dev = load_config(ROOT / '.local/application.properties')
    snapshot = 'SELECT id,version,title,content_revision,SHA2(content,256),sha256,byte_size,status,parse_state FROM knowledge_document ORDER BY id;'
    before, dev_before = sql(config, snapshot), sql(dev, snapshot)
    assert before, 'Create disposable document fixtures before this drill'
    # Explicitly discard only disposable metadata to recreate the previous schema shape.
    # Original document bytes, hashes, IDs, versions and states are retained.
    sql(config, "DROP TABLE document_metadata; DELETE FROM flyway_schema_history WHERE version='13';", migration=True)
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['12']]
    process = None
    try:
        with (ROOT / '.local/migration-metadata.log').open('wb') as log:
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
            assert sql(config, 'SELECT COUNT(*) FROM document_metadata;') == [[str(len(before))]]
            assert sql(config, "SELECT COUNT(*) FROM document_metadata WHERE source<>'' OR attribution<>'' OR effective_from IS NOT NULL OR expires_at IS NOT NULL OR replacement_document_id IS NOT NULL;") == [['0']]
            assert sql(config, 'SELECT COUNT(*) FROM document_metadata m JOIN knowledge_document d ON d.id=m.document_id WHERE m.updated_at<>d.created_at;') == [['0']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['13']]
            assert dev_before == sql(dev, snapshot)
            checks = ['V12-shaped schema migrated to V13', 'Document IDs, titles, versions, original and body hashes retained',
                      'Every existing document receives neutral metadata and unrestricted validity',
                      'Updated time starts at existing document creation time', 'Development documents unchanged']
            output = {'date': '2026-11-14', 'database': config['_schema'], 'passed': len(checks), 'failed': 0,
                      'documentsBackfilled': len(before), 'checks': checks,
                      'scope': 'Disposable metadata reset and V13 replay; not a production downgrade or rollback procedure'}
            (ROOT / 'docs/evidence/migration-metadata.json').write_text(json.dumps(output, indent=2), encoding='utf-8')
            print(f'{len(checks)} V12 to V13 migration checks passed.')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)


if __name__ == '__main__':
    main()
