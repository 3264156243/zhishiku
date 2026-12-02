"""Restore a cleaned-version snapshot in the disposable local test schema."""
import importlib.util
import json
from pathlib import Path
import subprocess
import time
import urllib.request
import uuid
from project_data import ROOT, audit, backup, load_config, sql

spec = importlib.util.spec_from_file_location('restore_test', ROOT / 'tools/restore-test.py')
restore_module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(restore_module)


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    if config['_schema'] != 'zhixu_security_test':
        raise ValueError('Disposable test schema required.')
    fixture = json.loads((ROOT / '.local/version-governance-fixture.json').read_text(encoding='utf-8'))
    document = int(fixture['document'])
    library = int(fixture['library'])
    assert sql(config, f'SELECT COUNT(*) FROM document_revision WHERE document_id={document} AND purged_at IS NOT NULL;') == [['2']]
    dev = load_config(ROOT / '.local/application.properties')
    before_dev = sql(dev, 'SELECT COUNT(*),COALESCE(SUM(version),0) FROM knowledge_document;')
    snapshot = ROOT / '.local/backups' / ('retention_' + uuid.uuid4().hex)
    manifest = backup(config, snapshot)
    assert manifest['objects'] and audit(config)['valid']
    checks = [{'name': '清理后数据库与持久原件快照通过核查', 'result': 'passed'}]
    sql(config, f"UPDATE document_revision SET purged_at=NULL WHERE document_id={document} AND revision_number=1; DELETE FROM document_text_chunk WHERE document_id={document}; UPDATE knowledge_document SET revision_keep_count=100 WHERE id={document}; UPDATE knowledge_library SET used_bytes=0 WHERE id={library};")
    destination = ROOT / '.local/restore-drill' / ('retention_' + uuid.uuid4().hex)
    started = time.perf_counter()
    restored = restore_module.restore(snapshot, config_path, destination)
    assert sql(config, f'SELECT COUNT(*) FROM document_revision WHERE document_id={document} AND purged_at IS NOT NULL;') == [['2']]
    assert sql(config, f'SELECT revision_keep_count FROM knowledge_document WHERE id={document};') == [['1']]
    assert sql(config, f'SELECT used_bytes FROM knowledge_library WHERE id={library};') == [[str(fixture['usedBytes'])]]
    assert int(sql(config, f'SELECT COUNT(*) FROM document_text_chunk WHERE document_id={document};')[0][0]) > 1
    assert int(sql(config, "SELECT COUNT(*) FROM audit_event WHERE action IN ('REVISION_PURGED_V1','REVISION_PURGED_V2');")[0][0]) == 2
    checks.append({'name': '实际恢复保留策略、清理标记、审计、容量和分段正文', 'result': 'passed'})
    restored_audit = audit(load_config(restored['config']))
    assert restored_audit['valid'] and restored_audit['verifiedObjects'] == len(manifest['objects'])
    checks.append({'name': '恢复至新存储目录后的原件哈希与大小一致', 'result': 'passed'})
    backend = ROOT / 'backend'
    log = (destination / 'backend.log').open('wb')
    process = subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe', '-jar', str(backend / 'target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
        '--server.port=8081', '--spring.config.import=file:' + Path(restored['config']).as_posix()], cwd=backend,
        stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
    try:
        for attempt in range(90):
            if process.poll() is not None:
                raise RuntimeError('Restored application exited. Inspect private drill log.')
            try:
                with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                    if response.status == 200:
                        break
            except Exception:
                time.sleep(.5)
        else:
            raise RuntimeError('Restored application startup timed out.')
        result = subprocess.run([r'C:\Program Files\nodejs\node.exe', str(ROOT / 'tools/restore-verify.cjs'), '--retention'], cwd=ROOT, capture_output=True, timeout=120)
        if result.returncode:
            raise RuntimeError('Retention recovery application verification failed: ' + result.stderr.decode('utf-8', errors='replace')[:1000])
        checks.append({'name': '恢复应用登录后旧版本继续返回410，当前正文原件及成员权限正确', 'result': 'passed'})
    finally:
        process.terminate()
        process.wait(timeout=30)
        log.close()
    assert before_dev == sql(dev, 'SELECT COUNT(*),COALESCE(SUM(version),0) FROM knowledge_document;')
    checks.append({'name': '开发库文档数量和版本汇总核对通过', 'result': 'passed'})
    output = {'date': '2026-11-14', 'database': config['_schema'], 'passed': len(checks), 'failed': 0,
              'objectsRestored': len(manifest['objects']), 'restoreToVerifiedApplicationSeconds': round(time.perf_counter() - started, 3),
              'checks': checks, 'scope': 'Local disposable test database. Cleared versions remain tombstoned after restore.'}
    (ROOT / 'docs/evidence/retention-restore-summary.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
    print(str(len(checks)) + ' cleaned-version restore checks passed.')


if __name__ == '__main__':
    main()
