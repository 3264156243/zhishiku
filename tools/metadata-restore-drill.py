"""Verify metadata, validity and replacement policy survive an actual test database restore."""
import importlib.util
import json
import socket
import subprocess
import time
import urllib.request
import uuid
from project_data import ROOT, audit, backup, load_config, sql

spec = importlib.util.spec_from_file_location('metadata_restore_test', ROOT / 'tools/restore-test.py')
restore_module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(restore_module)


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0, 'Stop isolated test service first'
    fixture = json.loads((ROOT / '.local/metadata-restore-fixture.json').read_text(encoding='utf-8'))
    document = int(fixture['document'])
    metadata_query = 'SELECT document_id,SHA2(source,256),SHA2(attribution,256),effective_from,expires_at,replacement_document_id,updated_at FROM document_metadata ORDER BY document_id;'
    document_query = 'SELECT id,version,SHA2(title,256),sha256 FROM knowledge_document ORDER BY id;'
    metadata_before, documents_before = sql(config, metadata_query), sql(config, document_query)
    assert metadata_before
    indexed_before = sql(config, 'SELECT document_id,chunk_number,SHA2(search_text,256) FROM document_search_chunk ORDER BY document_id,chunk_number;')
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, document_query)
    snapshot = ROOT / '.local/backups' / ('metadata_' + uuid.uuid4().hex)
    manifest = backup(config, snapshot)
    assert audit(config)['valid']
    checks = [{'name': '元数据、有效期、替代关系与搜索索引进入格式2一致性快照', 'result': 'passed'}]
    sql(config, f"UPDATE document_metadata SET source='restore-mutated',attribution='restore-mutated',effective_from='2099-01-01 00:00:00',expires_at=NULL,replacement_document_id=NULL; UPDATE knowledge_document SET title='restore-mutated',version=version+1 WHERE id={document}; DELETE FROM document_search_chunk WHERE document_id={document};")
    destination = ROOT / '.local/restore-drill' / ('metadata_' + uuid.uuid4().hex)
    started = time.perf_counter()
    restored = restore_module.restore(snapshot, config_path, destination)
    assert sql(config, metadata_query) == metadata_before
    assert sql(config, document_query) == documents_before
    checks.append({'name': '实际篡改测试元数据及标题后恢复，全部字段、日期、关系、更新时间和版本恢复一致', 'result': 'passed'})
    assert sql(config, 'SELECT document_id,chunk_number,SHA2(search_text,256) FROM document_search_chunk ORDER BY document_id,chunk_number;') == indexed_before
    restored_audit = audit(load_config(restored['config']))
    assert restored_audit['valid'] and restored_audit['verifiedObjects'] == len(manifest['objects'])
    checks.append({'name': '搜索块及持久原件引用从同一快照恢复并通过核查', 'result': 'passed'})
    with (destination / 'backend.log').open('wb') as log:
        process = subprocess.Popen([
            r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
            str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
            '--server.port=8081', '--spring.config.import=file:' + restored['config'].replace('\\', '/')],
            cwd=ROOT / 'backend', stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
        try:
            for _ in range(90):
                assert process.poll() is None, 'Restored application exited; inspect private log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            break
                except Exception:
                    time.sleep(.5)
            else:
                raise RuntimeError('Restored application startup timed out')
            verified = subprocess.run([r'C:\Program Files\nodejs\node.exe', str(ROOT / 'tools/metadata-restore-verify.cjs')],
                cwd=ROOT, timeout=120, capture_output=True)
            if verified.returncode:
                raise RuntimeError('Restored governance application verification failed: ' + verified.stderr.decode('utf-8', errors='replace')[:1000])
            checks.append({'name': '重启恢复应用后真实登录，默认及历史搜索规则、目标权限隐藏和原文哈希均正确', 'result': 'passed'})
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=30)
    assert dev_before == sql(dev, document_query)
    checks.append({'name': '专用测试库恢复未改变开发库文档、标题、版本和哈希', 'result': 'passed'})
    result = {'date': '2026-11-14', 'database': 'zhixu_security_test', 'passed': len(checks), 'failed': 0,
              'snapshotFormatVersion': 2, 'restoredMetadataRows': len(metadata_before),
              'restoreToVerifiedApplicationSeconds': round(time.perf_counter() - started, 3),
              'checks': checks, 'scope': 'Disposable local MySQL metadata restore drill; production recovery targets remain unevaluated'}
    (ROOT / 'docs/evidence/metadata-restore-summary.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print(f'{len(checks)} metadata and governance restore checks passed.')


if __name__ == '__main__':
    main()
