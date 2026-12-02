"""Check final-source evidence without printing private ledger, keys or restored data."""
import csv
import datetime
import hashlib
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
EVIDENCE = ROOT/'docs/evidence'


def read(name):
    return json.loads((EVIDENCE/name).read_text(encoding='utf-8-sig'))


def fingerprint(folder):
    value = hashlib.sha256()
    for path in sorted((ROOT/folder).rglob('*')):
        if path.is_file():
            value.update(str(path.relative_to(ROOT)).encode())
            value.update(path.read_bytes())
    return value


def main():
    backend = fingerprint('backend/src')
    backend.update((ROOT/'backend/pom.xml').read_bytes())
    h2, mysql = [read(f'backend-{engine}.json') for engine in ('h2','mysql')]
    assert h2['backendSourceSha256'] == mysql['backendSourceSha256'] == backend.hexdigest()
    assert h2['passed'] == mysql['passed'] == 180 and h2['failed'] == mysql['failed'] == 0
    assert {(t['class'],t['test']) for t in h2['tests']} == {(t['class'],t['test']) for t in mysql['tests']}
    unit = read('purge-ledger-unit.json')
    browser = read('document-purge-e2e-summary.json')
    preparation = read('purge-ledger-e2e-summary.json')
    recovery = read('purge-ledger-restore-summary.json')
    migration = read('purge-ledger-migration.json')
    assert unit['passed'] == 11 and unit['failed'] == 0
    assert browser['passed'] == 4 and browser['failed'] == browser['browserErrors'] == 0
    assert preparation['passed'] == 2 and preparation['failed'] == 0
    assert recovery['checksPassed'] == 14 and migration['checksPassed'] == 6
    assert migration['from'] == '61' and migration['to'] == '62'
    health = read('purge-ledger-local-health.json')
    assert health['developmentBindings'] == '127.0.0.1 only' and health['isolatedTestPortsClosed']
    assert all(item['status'] == 200 for item in health['checks'].values())
    for item in json.loads((ROOT/'docs/基线来源.json').read_text(encoding='utf-8'))['inputs']:
        assert hashlib.sha256(Path(item['path']).read_bytes()).hexdigest() == item['sha256']
    with (ROOT/'docs/需求追踪.csv').open(encoding='utf-8-sig',newline='') as stream:
        requirements = list(csv.DictReader(stream))
    with (ROOT/'docs/验收用例.csv').open(encoding='utf-8-sig',newline='') as stream:
        cases = list(csv.DictReader(stream))
    assert len(requirements) == 130 and len(cases) == 390
    assert sum(r['开发状态']=='完整实现' for r in requirements) == 8
    assert sum(r['开发状态'].startswith('部分实现') for r in requirements) == 71
    assert sum(r['开发状态']=='待开发' for r in requirements) == 51
    assert sum(r['执行状态'].startswith('通过') for r in cases) == 42
    assert sum(r['执行状态']=='未执行' for r in cases) == 348
    assert (ROOT/'docs/需求追踪.csv').read_bytes().startswith(b'\xef\xbb\xbf')
    build = (ROOT/'.local/round78-frontend-build.log').read_text(encoding='utf-8-sig',errors='replace')
    assert 'built in' in build
    assert 'BUILD SUCCESS' in (ROOT/'.local/round78-package.log').read_text(encoding='utf-8-sig',errors='replace')
    size = float(re.search(r'assets/index-[\w-]+\.js\s+([\d,.]+) kB',build)[1].replace(',',''))
    source_files = ['tools/purge_ledger.py','tools/restore-test.py','tools/project_data.py','tools/test_purge_ledger.py',
                    'tools/purge-ledger-e2e.cjs','tools/purge-ledger-fixture.py','tools/purge-ledger-restore-drill.py',
                    'tools/purge-ledger-restore-verify.cjs','tools/test-ledger-migration.py']
    result = {
        'round': 78, 'recordedAt': datetime.datetime.now().astimezone().isoformat(),
        'backendSourceSha256': backend.hexdigest(), 'frontendSourceSha256': fingerprint('frontend/src').hexdigest(),
        'backendJarSha256': hashlib.sha256((ROOT/'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar').read_bytes()).hexdigest(),
        'operationSourceSha256': {name: hashlib.sha256((ROOT/name).read_bytes()).hexdigest() for name in source_files},
        'regression': {'h2':180,'mysql':180,'newBackendChecks':4,'ledgerUnitChecks':11,'browserGroups':4,
                       'apiPreparationGroups':2,'preErasureRecoveryChecks':14,'migrationChecks':6,'failed':0,
                       'scope':'Selected seven backend classes; not the full application or formal acceptance suite'},
        'requirements': {'complete':8,'partial':71,'pending':51},
        'formalAcceptance': {'passed':42,'notExecuted':348,'newlyPassed':0},
        'olderBackupReplay': {'implemented':True,'target':'local zhixu_security_test only',
                              'baseline':'V62 initialized and ledger-enabled pre-erasure snapshots',
                              'export':'explicit operator action','automaticReliableExport':False,
                              'productionRestore':False,'independentExternalStorage':False},
        'build': {'backend':'passed','frontend':'passed','mainBundleKB':size,'bundleSizeWarning':True},
        'originalInputsSha256':'unchanged','externalModelCalls':False,'cloudDeployment':False,
        'localServices': health,
        'limits': ['Unexported erasures and loss/rollback of the entire trusted vault are not protected.',
                   'Legacy snapshots without identity/ledger enablement require separate review.',
                   'HMAC key holders can re-sign; key rotation and privileged tamper evidence pending.',
                   'Recovery assumes trusted offline operations and generated startup configuration.',
                   'No backup-copy erasure, production restore, multi-node fencing or RPO/RTO acceptance.']}
    (EVIDENCE/'purge-ledger-verification.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    print('Round78:180/180 backend checks,11 ledger checks,4 browser groups,2 API groups,14 recovery and6 migration checks verified.')


if __name__ == '__main__':
    main()
