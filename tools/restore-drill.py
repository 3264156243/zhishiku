"""Exercise verified backup/restore using ONLY disposable project test data."""
import datetime
import importlib.util
import json
from pathlib import Path
import shutil
import subprocess
import time
import urllib.request
import uuid
from project_data import ROOT, audit, backup, digest, load_config, sql, storage_root

spec = importlib.util.spec_from_file_location('restore_test', ROOT / 'tools/restore-test.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
checks = []


def passed(name):
    checks.append({'name': name, 'result': 'passed'})


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    if config['_schema'] != 'zhixu_security_test':
        raise ValueError('Disposable test schema required.')
    folder = storage_root(config)
    if folder != (ROOT / '.local/test-storage').resolve():
        raise ValueError('Fault injection requires the dedicated test-storage directory.')
    fixture = json.loads((ROOT / '.local/restore-fixture.json').read_text(encoding='utf-8'))
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, 'SELECT COUNT(*),COALESCE(SUM(version),0) FROM knowledge_document;')
    report = audit(config)
    assert report['valid'] and report['verifiedObjects'] >= 8
    passed('正常当前文档、历史修订、任务原件和上传分片均通过哈希与大小核查')
    first = folder / report['objects'][0]['key']
    held = folder / (uuid.uuid4().hex + '.held')
    first.rename(held)
    try:
        assert any(issue['kind'] == 'missing' for issue in audit(config)['issues'])
    finally:
        held.rename(first)
    passed('移走测试原件后识别缺失，恢复原件后重新有效')
    original = first.read_bytes()
    try:
        first.write_bytes(b'corrupted-test-data')
        assert any(issue['kind'] == 'corrupt' for issue in audit(config)['issues'])
    finally:
        first.write_bytes(original)
    passed('损坏测试原件后识别校验失败，随后还原')
    orphan = folder / uuid.uuid4().hex
    staging = folder / (uuid.uuid4().hex + '.part')
    orphan.write_bytes(b'orphan-fixture')
    staging.write_bytes(b'partial-fixture')
    try:
        checked = audit(config)
        assert any(item['key'] == orphan.name for item in checked['unreferenced'])
        assert any(item['key'] == staging.name for item in checked['staging'])
        passed('无引用对象和未完成暂存文件分别出现在只读核查结果')
        sql(config, "UPDATE document_task SET state='RUNNING',attempts=1,lease_token='drill-before-restore',lease_until=DATE_ADD(CURRENT_TIMESTAMP(6),INTERVAL 180 SECOND) WHERE document_id=" + str(fixture['failedRevisionDocument']) + ' AND revision_number=3;')
        sql(config, "UPDATE document_revision SET parse_state='RUNNING' WHERE document_id=" + str(fixture['failedRevisionDocument']) + ' AND revision_number=3;')
        stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        snapshot = ROOT / '.local/backups' / ('restore_drill_' + stamp)
        backup_started = time.perf_counter()
        manifest = backup(config, snapshot)
        backup_seconds = round(time.perf_counter() - backup_started, 3)
        copied_keys = {item['key'] for item in manifest['objects']}
        upload_keys = {row[0] for row in sql(config, 'SELECT object_key FROM upload_chunk;')}
        assert copied_keys.isdisjoint(upload_keys) and orphan.name not in copied_keys and staging.name not in copied_keys
        passed('快照校验SQL及持久原件，排除临时上传、无引用对象和暂存文件')
    finally:
        orphan.unlink()
        staging.unlink()
    database_file = snapshot / 'database.sql'
    before = sql(config, 'SELECT COUNT(*) FROM knowledge_document;')
    with database_file.open('ab') as output:
        output.write(b'\n-- tampered checksum fixture\n')
    rejected = False
    try:
        module.restore(snapshot, config_path, ROOT / '.local/restore-drill' / uuid.uuid4().hex)
    except ValueError:
        rejected = True
    finally:
        with database_file.open('r+b') as output:
            output.truncate(database_file.stat().st_size - len(b'\n-- tampered checksum fixture\n'))
    assert rejected and before == sql(config, 'SELECT COUNT(*) FROM knowledge_document;')
    passed('SQL快照篡改在任何数据库变更前被拒绝')
    object_file = snapshot / 'objects' / manifest['objects'][0]['key']
    saved_object = object_file.read_bytes()
    try:
        object_file.write_bytes(b'tampered-original')
        rejected = False
        try:
            module.restore(snapshot, config_path, ROOT / '.local/restore-drill' / uuid.uuid4().hex)
        except ValueError:
            rejected = True
        assert rejected and before == sql(config, 'SELECT COUNT(*) FROM knowledge_document;')
    finally:
        object_file.write_bytes(saved_object)
    passed('原件快照篡改在任何数据库变更前被拒绝')
    # Deliberately change test data to prove the database import actually restores it.
    sql(config, "UPDATE knowledge_document SET content='restore-drill-mutated' WHERE id=" + str(fixture['documents'][0]['id']) + ';')
    destination = ROOT / '.local/restore-drill' / stamp
    restore_started = time.perf_counter()
    restored = module.restore(snapshot, config_path, destination)
    restored_config = load_config(restored['config'])
    after = audit(restored_config)
    assert after['valid'] and after['verifiedObjects'] == len(manifest['objects'])
    assert sql(config, 'SELECT COUNT(*) FROM upload_session;') == [['0']]
    assert sql(config, 'SELECT SUM(reserved_bytes) FROM knowledge_library;') == [['0']]
    assert sql(config, "SELECT state,attempts,lease_token FROM document_task WHERE document_id=" + str(fixture['failedRevisionDocument']) + ' AND revision_number=3;') == [['QUEUED', '0', 'NULL']]
    passed('实际导入测试数据库并恢复至全新对象目录，全部持久原件再次通过校验')
    passed('恢复后清空临时上传及预留容量，在途任务撤销旧租约并重新排队')
    backend = ROOT / 'backend'
    log = (destination / 'backend.log').open('wb')
    process = subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
        str(backend / 'target/knowledge-backend-0.1.0-SNAPSHOT.jar'), '--server.port=8081',
        '--spring.config.import=file:' + Path(restored['config']).as_posix()], cwd=backend,
        stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
    try:
        for attempt in range(90):
            if process.poll() is not None:
                raise RuntimeError('Restored test service failed to start; inspect private drill log.')
            try:
                with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                    if response.status == 200:
                        break
            except Exception:
                time.sleep(.5)
        else:
            raise RuntimeError('Restored test service startup timed out.')
        result = subprocess.run([r'C:\Program Files\nodejs\node.exe', str(ROOT / 'tools/restore-verify.cjs')], cwd=ROOT, timeout=120, capture_output=True)
        if result.returncode:
            raise RuntimeError('Restored application verification failed: ' + result.stderr.decode('utf-8', errors='replace')[:1000])
        restore_seconds = round(time.perf_counter() - restore_started, 3)
        passed('恢复应用实际登录后当前/历史正文与原件SHA一致，草稿和任务权限仍有效')
    finally:
        process.terminate()
        process.wait(timeout=30)
        log.close()
    assert dev_before == sql(dev, 'SELECT COUNT(*),COALESCE(SUM(version),0) FROM knowledge_document;')
    passed('开发库文档数量和版本汇总在专用测试恢复前后保持一致')
    output = {'date': '2026-11-14', 'database': 'zhixu_security_test', 'passed': len(checks), 'failed': 0,
              'snapshotFormatVersion': 2, 'backupDurationSeconds': backup_seconds, 'restoreToVerifiedApplicationSeconds': restore_seconds, 'objectsRestored': len(manifest['objects']), 'checks': checks,
              'scope': 'Local disposable MySQL schema restore drill. Production recovery targets remain unevaluated.'}
    (ROOT / 'docs/evidence/restore-drill-summary.json').write_text(json.dumps(output,ensure_ascii=False,indent=2),encoding='utf-8')
    print(str(len(checks)) + ' storage and actual restore checks passed.')


if __name__ == '__main__':
    main()
