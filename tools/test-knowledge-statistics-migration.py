"""Replay V42->V43 and restore modified numeric usage records in the isolated schema."""
import datetime
import hashlib
import importlib.util
import json
import socket
import subprocess
import time
import urllib.request
import uuid
from pathlib import Path
from project_data import ROOT, audit, backup, load_config, sql


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0
    assert sql(config, 'SELECT MAX(version+0) FROM flyway_schema_history WHERE success=1;') == [['43']]
    fixture = json.loads((ROOT / '.local/knowledge-statistics-fixture.json').read_text(encoding='utf-8'))
    core = [f'SELECT * FROM {table} ORDER BY 1,2;' for table in ['app_user', 'knowledge_library', 'library_member', 'knowledge_document', 'document_revision', 'department', 'audit_event', 'knowledge_conversation', 'conversation_turn']]
    new_tables = ['usage_metric', 'usage_collection_state']
    extra = [f'SELECT * FROM {table} ORDER BY 1,2;' for table in new_tables]
    before = [sql(config, query) for query in core]
    grants = [sql(config, query) for query in extra]
    assert all(grants), 'Run combined browser fixtures before the replay'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = [sql(dev, query) for query in core]
    dev_version = sql(dev, 'SELECT MAX(version+0) FROM flyway_schema_history WHERE success=1;')
    snapshot = ROOT / '.local/backups' / ('knowledge_statistics_' + uuid.uuid4().hex)
    backup(config, snapshot)

    def start(config_file):
        log = (ROOT / '.local/statistics-migration.log').open('ab')
        process = subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar', str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'), '--server.port=8081', '--spring.config.import=file:' + str(config_file).replace('\\', '/'), '--knowledge.tasks.enabled=false'], cwd=ROOT / 'backend', stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
        log.close()
        try:
            for _ in range(120):
                assert process.poll() is None, 'Inspect private migration log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            return process
                except Exception:
                    time.sleep(.5)
            raise RuntimeError('Migration startup timed out')
        except BaseException:
            process.terminate(); process.wait(timeout=30)
            raise

    sql(config, '\n'.join('DROP TABLE ' + table + ';' for table in new_tables) + "\nDELETE FROM flyway_schema_history WHERE version='43';", migration=True)
    process = None
    spec = importlib.util.spec_from_file_location('statistics_restore', ROOT / 'tools/restore-test.py')
    module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
    destination = ROOT / '.local/restore-drill' / ('knowledge_statistics_' + uuid.uuid4().hex)
    try:
        process = start(config_path)
        assert sql(config, 'SELECT MAX(version+0) FROM flyway_schema_history WHERE success=1;') == [['43']]
        assert [sql(config, query) for query in core] == before
        assert sql(config, 'SELECT COUNT(*) FROM usage_metric;') == [['0']]
        assert sql(config, 'SELECT COUNT(*) FROM usage_collection_state;') == [['1']]
    finally:
        if process and process.poll() is None:
            process.terminate(); process.wait(timeout=30)
        restored = module.restore(snapshot, config_path, destination)
    assert [sql(config, query) for query in core] == before
    assert [sql(config, query) for query in extra] == grants
    # Perform real destructive changes, then restore the same verified snapshot again.
    sql(config, "UPDATE usage_collection_state SET started_at=TIMESTAMPADD(DAY,1,started_at); DELETE FROM usage_metric; DELETE FROM audit_event;")
    assert [sql(config, query) for query in extra] != grants
    destination2 = ROOT / '.local/restore-drill' / ('knowledge_statistics_changed_' + uuid.uuid4().hex)
    restored = module.restore(snapshot, config_path, destination2)
    assert [sql(config, query) for query in core] == before
    assert [sql(config, query) for query in extra] == grants
    restored_config = load_config(restored['config'])
    objects = audit(restored_config)
    assert objects['valid'] and objects['verifiedObjects'] > 0
    process = start(Path(restored['config']))
    try:
        subprocess.run(['node', str(ROOT / 'tools/knowledge-statistics-restore-verify.cjs')], cwd=ROOT, check=True)
    finally:
        process.terminate(); process.wait(timeout=30)
    assert [sql(dev, query) for query in core] == dev_before
    assert sql(dev, 'SELECT MAX(version+0) FROM flyway_schema_history WHERE success=1;') == dev_version
    checks = ['V42 to V43 preserves accounts, libraries, permissions, documents, conversations and audit', 'new collection starts without invented historical events', 'numeric usage events, collection start and audit actually changed before restoration', 'restoration reproduces original events and collection timestamp', 'restored original file checksums match', 'authenticated aggregates and document ACL reverified after restoration', 'development schema and business data unchanged']
    result = {'recordedAt': datetime.datetime.now(datetime.timezone.utc).isoformat(), 'schema': 'zhixu_security_test', 'from': 42, 'to': 43, 'passed': len(checks), 'failed': 0, 'checks': checks, 'restoredObjects': objects['verifiedObjects'], 'metricsDigest': hashlib.sha256(json.dumps(grants).encode()).hexdigest()}
    (ROOT / 'docs/evidence/knowledge-statistics-migration-restore.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    print('Knowledge statistics migration and real restoration: 7 checks passed.')


if __name__ == '__main__':
    main()
