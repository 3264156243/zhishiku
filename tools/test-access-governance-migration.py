"""Replay V40->V42 and restore actual modified grant state in the isolated schema."""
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
    assert sql(config, 'SELECT MAX(version+0) FROM flyway_schema_history WHERE success=1;') == [['42']]
    fixture = json.loads((ROOT / '.local/access-governance-fixture.json').read_text(encoding='utf-8'))
    core = [f'SELECT * FROM {table} ORDER BY 1,2;' for table in ['app_user', 'knowledge_library', 'library_member', 'knowledge_document', 'document_revision', 'department', 'audit_event']]
    new_tables = ['library_group_grant', 'user_group_member', 'user_group_department', 'user_group_account', 'user_group', 'library_access_request', 'library_access_entry']
    extra = [f'SELECT * FROM {table} ORDER BY 1,2;' for table in new_tables]
    before = [sql(config, query) for query in core]
    grants = [sql(config, query) for query in extra]
    assert all(grants), 'Run combined browser fixtures before the replay'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = [sql(dev, query) for query in core]
    dev_version = sql(dev, 'SELECT MAX(version+0) FROM flyway_schema_history WHERE success=1;')
    snapshot = ROOT / '.local/backups' / ('access_governance_' + uuid.uuid4().hex)
    backup(config, snapshot)

    def start(config_file):
        log = (ROOT / '.local/access-governance-migration.log').open('ab')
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

    sql(config, '\n'.join('DROP TABLE ' + table + ';' for table in new_tables) + "\nDELETE FROM flyway_schema_history WHERE version IN ('41','42');", migration=True)
    process = None
    spec = importlib.util.spec_from_file_location('access_restore', ROOT / 'tools/restore-test.py')
    module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
    destination = ROOT / '.local/restore-drill' / ('access_governance_' + uuid.uuid4().hex)
    try:
        process = start(config_path)
        assert sql(config, 'SELECT MAX(version+0) FROM flyway_schema_history WHERE success=1;') == [['42']]
        assert [sql(config, query) for query in core] == before
        assert all(sql(config, f'SELECT COUNT(*) FROM {table};') == [['0']] for table in new_tables)
    finally:
        if process and process.poll() is None:
            process.terminate(); process.wait(timeout=30)
        restored = module.restore(snapshot, config_path, destination)
    assert [sql(config, query) for query in core] == before
    assert [sql(config, query) for query in extra] == grants
    # Perform real destructive changes, then restore the same verified snapshot again.
    sql(config, f"UPDATE user_group SET enabled=NOT enabled,version=version+1; UPDATE library_access_request SET state='REVOKED',pending_slot=NULL,version=version+1 WHERE state='APPROVED'; DELETE FROM library_group_grant; DELETE FROM audit_event;")
    assert [sql(config, query) for query in extra] != grants
    destination2 = ROOT / '.local/restore-drill' / ('access_governance_changed_' + uuid.uuid4().hex)
    restored = module.restore(snapshot, config_path, destination2)
    assert [sql(config, query) for query in core] == before
    assert [sql(config, query) for query in extra] == grants
    restored_config = load_config(restored['config'])
    objects = audit(restored_config)
    assert objects['valid'] and objects['verifiedObjects'] > 0
    process = start(Path(restored['config']))
    try:
        subprocess.run(['node', str(ROOT / 'tools/access-governance-restore-verify.cjs')], cwd=ROOT, check=True)
    finally:
        process.terminate(); process.wait(timeout=30)
    assert [sql(dev, query) for query in core] == dev_before
    assert sql(dev, 'SELECT MAX(version+0) FROM flyway_schema_history WHERE success=1;') == dev_version
    checks = ['V40 to V42 migrations preserve accounts, libraries, personal grants, documents, departments and audit', 'new request and group tables start empty without widening existing permissions', 'actual group status, grants, approved requests and audit modified before restoration', 'restoration reproduces every original request and group row', 'restored originals match object checksums', 'authenticated read, denied download, expiry and administrative isolation verified after restoration', 'development schema and business data unchanged']
    result = {'recordedAt': datetime.datetime.now(datetime.timezone.utc).isoformat(), 'schema': 'zhixu_security_test', 'from': 40, 'to': 42, 'passed': len(checks), 'failed': 0, 'checks': checks, 'restoredObjects': objects['verifiedObjects'], 'grantDigest': hashlib.sha256(json.dumps(grants).encode()).hexdigest()}
    (ROOT / 'docs/evidence/access-governance-migration-restore.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    print('Access governance migration and real restoration: 7 checks passed.')


if __name__ == '__main__':
    main()
