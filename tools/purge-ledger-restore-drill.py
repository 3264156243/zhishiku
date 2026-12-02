"""Real pre-erasure backup drill. Destructive operations ONLY in zhixu_security_test."""
import datetime
import importlib.util
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import time
import urllib.request
import uuid
from unittest.mock import patch

from project_data import ROOT, audit, load_config, sql
import purge_ledger as ledger


def launch(config_file, folder, blocked=False):
    log_path = folder / ('blocked-startup.log' if blocked else 'restored-startup.log')
    log = log_path.open('wb')
    process = subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
                                str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
                                '--spring.config.import=file:' + Path(config_file).as_posix(),
                                '--knowledge.answer.provider=mock', '--knowledge.answer.management-enabled=false',
                                '--knowledge.tasks.enabled=false', '--knowledge.purge.cleanup-enabled=false'],
                               cwd=ROOT/'backend', stdout=log, stderr=subprocess.STDOUT,
                               creationflags=subprocess.CREATE_NO_WINDOW)
    try:
        for _ in range(100):
            if process.poll() is not None:
                if blocked:
                    assert process.returncode != 0 and '恢复尚未完成销毁台账' in log_path.read_text(encoding='utf-8')
                    return None, None
                raise RuntimeError('Restored application failed; inspect private log.')
            try:
                with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=.5) as response:
                    if response.status == 200:
                        if blocked:
                            raise AssertionError('Incomplete recovery must never become healthy.')
                        return process, log
            except (OSError, TimeoutError):
                pass
            time.sleep(.4)
        raise RuntimeError('Recovery startup check timed out.')
    except BaseException:
        if process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
        raise
    finally:
        if process.poll() is not None:
            log.close()


def main():
    # Resolve the shared HTTP/browser harness before importing or resetting any restore data.
    subprocess.run([r'C:\Program Files\nodejs\node.exe', '-e', 'require(process.argv[1])',
                    os.environ.get('PLAYWRIGHT_MODULE', 'playwright')], cwd=ROOT/'tools', check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    fixture = json.loads((ROOT/'.local/purge-ledger-fixture.json').read_text(encoding='utf-8'))
    config_file = ROOT/'.local/e2e.properties'
    config = load_config(config_file)
    ledger.offline_target(config)
    vault = Path(fixture['vault'])
    expected = fixture['ledgerSha256']
    snapshot = Path(fixture['snapshot'])
    checks = []
    dev = load_config(ROOT/'.local/application.properties')
    fingerprint_query = 'SELECT id,version,sha256,byte_size,deleted_at FROM knowledge_document ORDER BY id;'
    dev_before = sql(dev, fingerprint_query)
    spec = importlib.util.spec_from_file_location('ledger_restore', ROOT/'tools/restore-test.py')
    restore = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(restore)
    run = uuid.uuid4().hex
    base = ROOT/'.local/restore-drill'/('ledger_'+run)
    base.mkdir(parents=True)
    original_state = sql(config, fingerprint_query)

    def reject(operation):
        try:
            operation()
        except (ValueError, RuntimeError):
            return
        raise AssertionError('Expected offline recovery rejection.')

    reject(lambda: restore.restore(snapshot, config_file, base/'missing-vault'))
    assert sql(config, fingerprint_query) == original_state
    checks.append('required vault missing: rejected before database changes')
    modified = base/'tampered-vault'
    shutil.copytree(vault, modified)
    head = ledger.authenticate(ledger.read_json(modified/'head.json'), ledger.key_of(modified))
    selected = modified/f"ledger-{head['sequence']}.json"
    content = ledger.read_json(selected)
    content['payload']['records'][0]['receipt']['reason'] = '篡改'
    ledger.atomic(selected, content)
    reject(lambda: restore.restore(snapshot, config_file, base/'invalid-signature', modified))
    assert sql(config, fingerprint_query) == original_state
    checks.append('tampered ledger: rejected before database changes')

    wrong = base/'wrong-snapshot'
    shutil.copytree(snapshot, wrong)
    manifest = ledger.read_json(wrong/'manifest.json')
    manifest['dataInstance'] = str(uuid.uuid4())
    ledger.atomic(wrong/'manifest.json', manifest)
    reject(lambda: restore.restore(wrong, config_file, base/'wrong-instance', vault))
    assert sql(config, fingerprint_query) == original_state
    checks.append('different data instance: rejected before database changes')

    manifest['dataInstance'] = json.loads((snapshot/'manifest.json').read_text(encoding='utf-8'))['dataInstance']
    manifest['purgeLedgerRequired'] = False
    ledger.atomic(wrong/'manifest.json', manifest)
    bypass = base/'manifest-flag-bypass'
    reject(lambda: restore.restore(wrong, config_file, bypass))
    assert load_config(bypass/'application.properties')['knowledge.recovery.required-ledger-sha256'] == 'RECOVERY_INCOMPLETE'
    checks.append('removed manifest flag: restored database still requires ledger and configuration remains blocked')

    # Simulate process/replay failure AFTER the old database and originals were imported.
    interrupted = base/'interrupted'
    with patch.object(ledger, 'apply', side_effect=RuntimeError('simulated recovery interruption')):
        reject(lambda: restore.restore(snapshot, config_file, interrupted, vault))
    interrupted_config = load_config(interrupted/'application.properties')
    assert interrupted_config['knowledge.recovery.required-ledger-sha256'] == 'RECOVERY_INCOMPLETE'
    assert sql(config, 'SELECT COUNT(*) FROM document_purge;') == [['0']]
    doc, external = int(fixture['document']), int(fixture['external'])
    assert int(sql(config, f'SELECT LENGTH(content) FROM knowledge_document WHERE id={doc};')[0][0]) > 0
    if fixture.get('publicationRecords'):
        assert sql(config, f'SELECT COUNT(*) FROM embedding_index_publication WHERE document_id IN ({doc},{external});') == [[str(fixture['publicationRecords'])]]
    if fixture.get('indexSnapshots'):
        for table in ['embedding_index_snapshot', 'embedding_snapshot_chunk']:
            assert sql(config, f'SELECT COUNT(*) FROM {table} WHERE document_id IN ({doc},{external});') == [[str(fixture['indexSnapshots'])]]
    if fixture.get('targetGenerations'):
        for table in ['embedding_target_generation','embedding_target_chunk']:
            assert sql(config, f'SELECT COUNT(*) FROM {table} WHERE document_id IN ({doc},{external});') == [[str(fixture['targetGenerations'])]]
    launch(interrupted/'application.properties', base, blocked=True)
    if fixture.get('targetJobs'):
        assert sql(config,'SELECT COUNT(*) FROM embedding_target_job;') == [[str(fixture['targetJobs'])]]
    checks.append('post-import interruption: restored plaintext exists only offline; real application startup rejected')

    before = sql(config, fingerprint_query)
    quota_before = sql(config, 'SELECT id,used_bytes FROM knowledge_library ORDER BY id;')
    sql(config, f"INSERT INTO document_retention_hold(document_id,active,version,reason,changed_by,changed_at) VALUES ({external},TRUE,1,'恢复冻结保护','operator',CURRENT_TIMESTAMP(6));")
    reject(lambda: ledger.apply(config, vault, expected))
    assert sql(config, 'SELECT COUNT(*) FROM document_purge;') == [['0']]
    assert sql(config, fingerprint_query) == before and sql(config, 'SELECT id,used_bytes FROM knowledge_library ORDER BY id;') == quota_before
    sql(config, f'DELETE FROM document_retention_hold WHERE document_id={external};')
    checks.append('later-record hold conflict: entire earlier replay, payload and capacity changes rolled back')

    sql(config, f'UPDATE knowledge_document SET created_at=created_at+INTERVAL 1 DAY WHERE id={external};')
    reject(lambda: ledger.apply(config, vault, expected))
    assert sql(config, 'SELECT COUNT(*) FROM document_purge;') == [['0']]
    sql(config, f'UPDATE knowledge_document SET created_at=created_at-INTERVAL 1 DAY WHERE id={external};')
    checks.append('document identity conflict: replay rejected without committed tombstones')

    result = ledger.apply(interrupted_config, vault, expected)
    assert result['applied'] == 3 and result['absentDocuments'] == 1 and result['queuedObjects'] == 1
    if fixture.get('publicationRecords'):
        assert sql(config, f'SELECT COUNT(*) FROM embedding_index_publication WHERE document_id IN ({doc},{external});') == [['0']]
        sql(config, f"INSERT INTO embedding_index_publication(document_id,build_id,document_version,content_revision,model,dimensions,chunk_count,chunk_algorithm,chunk_max_code_points,chunk_min_boundary_code_points) VALUES ({doc},UUID(),0,1,'restored-fixture',1024,1,'fixture',240,100);")
        reject(lambda: ledger.apply(interrupted_config, vault, expected))
        sql(config, f'DELETE FROM embedding_index_publication WHERE document_id={doc};')
        checks.append('V67 publication records scrubbed on replay; historical metadata reintroduced behind a tombstone is rejected')
    if fixture.get('indexSnapshots'):
        for table in ['embedding_index_snapshot', 'embedding_snapshot_chunk']:
            assert sql(config, f'SELECT COUNT(*) FROM {table} WHERE document_id IN ({doc},{external});') == [['0']]
        sql(config, f"INSERT INTO embedding_index_snapshot(id,document_id,source_build_id,document_version,content_revision,model,dimensions,chunk_count,chunk_algorithm,chunk_max_code_points,chunk_min_boundary_code_points,integrity_sha256) VALUES (UUID(),{doc},UUID(),0,1,'restored-fixture',1024,1,'fixture',240,100,REPEAT('0',64));")
        reject(lambda: ledger.apply(interrupted_config, vault, expected))
        sql(config, f'DELETE FROM embedding_index_snapshot WHERE document_id={doc};')
        checks.append('V68 vector snapshots and chunks scrubbed on replay; snapshot reintroduced behind tombstone is rejected')
    if fixture.get('targetGenerations'):
        for table in ['embedding_target_generation','embedding_target_chunk']:
            assert sql(config, f'SELECT COUNT(*) FROM {table} WHERE document_id IN ({doc},{external});') == [['0']]
        sql(config, f"INSERT INTO embedding_target_generation(id,document_id,library_id,target_version,content_revision,document_version,provider,model,dimensions,profile_sha256,plan_sha256,total_chunks,created_by) SELECT UUID(),id,library_id,1,content_revision,version,'fixture','restored-fixture',4096,REPEAT('0',64),REPEAT('0',64),1,'fixture' FROM knowledge_document WHERE id={doc};")
        reject(lambda: ledger.apply(interrupted_config, vault, expected))
        sql(config, f'DELETE FROM embedding_target_generation WHERE document_id={doc};')
        checks.append('V70 target generations and 4096-dimension chunks scrubbed on replay; candidates behind a tombstone reject startup approval')
    if fixture.get('targetJobs'):
        assert sql(config,'SELECT COUNT(*) FROM embedding_target_job;') == [['0']]
        checks.append('V71 candidate job queue scrubbed on replay; restored erased sources cannot resume model work')
    sequence = int(sql(config, "SET SESSION information_schema_stats_expiry=0; SELECT AUTO_INCREMENT FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='knowledge_document';")[0][0])
    assert sequence > fixture['late']
    assert sql(config, f'SELECT LENGTH(content),LENGTH(original_data),byte_size FROM knowledge_document WHERE id IN ({doc},{external}) ORDER BY id;') == [['0','0','0'],['0','0','0']]
    assert int(sql(config, f'SELECT used_bytes FROM knowledge_library WHERE id={int(fixture["library"])};')[0][0]) == fixture['quota']
    checks.append('pre-erasure backup reapplication: content scrubbed, original queued, restored logical capacity recalculated')
    checks.append('document created after backup: absent-document tombstone retained and AUTO_INCREMENT range reserved')

    replay_state = sql(config, fingerprint_query)
    audit_count = sql(config, "SELECT COUNT(*) FROM audit_event WHERE action='DESTRUCTION_LEDGER_REAPPLIED';")
    again = ledger.apply(interrupted_config, vault, expected)
    assert again['applied'] == 0 and again['alreadyApplied'] == 3
    assert sql(config, fingerprint_query) == replay_state
    assert sql(config, "SELECT COUNT(*) FROM audit_event WHERE action='DESTRUCTION_LEDGER_REAPPLIED';") == audit_count
    checks.append('repeat replay: no second capacity release, version change or duplicate application audit')

    sql(config, f"UPDATE document_revision SET content='unexpected restored revision payload' WHERE document_id={doc};")
    reject(lambda: ledger.apply(interrupted_config, vault, expected))
    sql(config, f"UPDATE document_revision SET content='' WHERE document_id={doc};")
    checks.append('existing tombstone with restored revision payload: rejected rather than silently treated as idempotent')

    # Supported retry command finalizes the generated blocked configuration only after commit.
    retried = subprocess.run(['py', '-3.13', str(ROOT/'tools/purge_ledger.py'), 'apply', '--config',
                              str(interrupted/'application.properties'), '--vault', str(vault), '--expected-head', expected],
                             cwd=ROOT, capture_output=True, timeout=60)
    (base/'retry.log').write_bytes(retried.stdout+retried.stderr)
    assert retried.returncode == 0
    process, log = launch(interrupted/'application.properties', base)
    try:
        verified = subprocess.run([r'C:\Program Files\nodejs\node.exe', str(ROOT/'tools/purge-ledger-restore-verify.cjs')],
                                  cwd=ROOT, capture_output=True, timeout=45)
        (base/'application-verification.log').write_bytes(verified.stdout+verified.stderr)
        assert verified.returncode == 0, 'Inspect private restored application verification log.'
    finally:
        if process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
        log.close()
    checks.append('real restored application: read404/restore410, receipt, physical retry, unrelated >256KiB original exact SHA and quota')
    restored_config = load_config(interrupted/'application.properties')
    assert audit(restored_config)['valid']
    assert sql(dev, fingerprint_query) == dev_before
    checks.append('restored durable storage verified; development data unchanged')

    # Run the normal end-to-end wrapper too, without injected failure.
    normal = restore.restore(snapshot, config_file, base/'normal', vault)
    assert normal['destructionLedger']['applied'] == 3
    assert load_config(normal['config'])['knowledge.recovery.required-ledger-sha256'] == expected
    checks.append('normal restore wrapper completes replay and writes a matching startup checkpoint')
    output = {'recordedAt': datetime.datetime.now().astimezone().isoformat(), 'schema': 'zhixu_security_test',
              'checksPassed': len(checks), 'checks': checks, 'ledgerSha256': expected,
              'scope': 'V62 initialized/ledger-enabled pre-erasure snapshot, isolated local MySQL only',
              'limits': ['unexported deletion events and loss/rollback of the entire trusted vault are not covered',
                         'legacy snapshots without data identity require separate review', 'production restore and independent external storage deployment pending']}
    (ROOT/'docs/evidence/purge-ledger-restore-summary.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
    print(f"Pre-erasure backup recovery: {len(checks)} checks passed.")


if __name__ == '__main__':
    main()
