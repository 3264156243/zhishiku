"""Record round79 final-source evidence; no private credentials/ledger payloads are read out."""
import csv,datetime,hashlib,json,re
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
EVIDENCE=ROOT/'docs/evidence'

def read(name):
    return json.loads((EVIDENCE/name).read_text(encoding='utf-8-sig'))

def fingerprint(folder):
    value=hashlib.sha256()
    for path in sorted((ROOT/folder).rglob('*')):
        if path.is_file():
            value.update(str(path.relative_to(ROOT)).encode());value.update(path.read_bytes())
    return value

def main():
    backend=fingerprint('backend/src');backend.update((ROOT/'backend/pom.xml').read_bytes())
    h2,mysql=[read(f'backend-{engine}.json') for engine in ('h2','mysql')]
    assert h2['backendSourceSha256']==mysql['backendSourceSha256']==backend.hexdigest()
    assert h2['passed']==mysql['passed']==186 and h2['failed']==mysql['failed']==0
    assert {(t['class'],t['test']) for t in h2['tests']}=={(t['class'],t['test']) for t in mysql['tests']}
    unit=read('purge-ledger-unit.json');browser=read('ledger-worker-e2e-summary.json')
    original_ui=read('document-purge-e2e-summary.json');preparation=read('purge-ledger-e2e-summary.json')
    worker=read('ledger-worker-recovery.json');restore=read('purge-ledger-restore-summary.json')
    migration=read('ledger-worker-migration.json');health=read('ledger-worker-local-health.json')
    assert unit['passed']==13 and unit['failed']==0
    assert browser['passed']==3 and browser['failed']==browser['browserErrors']==0
    assert original_ui['passed']==4 and original_ui['failed']==original_ui['browserErrors']==0
    assert preparation['passed']==2 and preparation['failed']==0
    assert worker['checksPassed']==7 and restore['checksPassed']==14
    assert migration['checksPassed']==7 and migration['from']=='62' and migration['to']=='63'
    assert health['developmentBindings']=='127.0.0.1 only' and health['isolatedTestPortsClosed']
    assert all(v['status']==200 for v in health['checks'].values())
    assert health['ledgerWorker']['workerHealthy'] and health['ledgerWorker']['pending']==0
    for item in read('../基线来源.json')['inputs']:
        assert hashlib.sha256(Path(item['path']).read_bytes()).hexdigest()==item['sha256']
    with (ROOT/'docs/需求追踪.csv').open(encoding='utf-8-sig',newline='') as stream:
        requirements=list(csv.DictReader(stream))
    with (ROOT/'docs/验收用例.csv').open(encoding='utf-8-sig',newline='') as stream:
        cases=list(csv.DictReader(stream))
    assert len(requirements)==130 and len(cases)==390
    assert sum(r['开发状态']=='完整实现' for r in requirements)==8
    assert sum(r['开发状态'].startswith('部分实现') for r in requirements)==71
    assert sum(r['开发状态']=='待开发' for r in requirements)==51
    assert sum(r['执行状态'].startswith('通过') for r in cases)==42
    assert sum(r['执行状态']=='未执行' for r in cases)==348
    assert (ROOT/'docs/需求追踪.csv').read_bytes().startswith(b'\xef\xbb\xbf')
    build=(ROOT/'.local/round79-frontend-build.log').read_text(encoding='utf-8-sig',errors='replace')
    assert 'built in' in build
    assert 'BUILD SUCCESS' in (ROOT/'.local/round79-package.log').read_text(encoding='utf-8-sig',errors='replace')
    size=float(re.search(r'assets/index-[\w-]+\.js\s+([\d,.]+) kB',build)[1].replace(',',''))
    files=['tools/purge_ledger.py','tools/purge-ledger-worker.py','tools/project_data.py','tools/restore-test.py',
           'tools/start.ps1','tools/stop.ps1','tools/configure-purge-ledger.py','tools/test_purge_ledger.py',
           'tools/test-ledger-worker-recovery.py','tools/purge-ledger-worker-e2e.cjs']
    result={'round':79,'recordedAt':datetime.datetime.now().astimezone().isoformat(),
            'backendSourceSha256':backend.hexdigest(),'frontendSourceSha256':fingerprint('frontend/src').hexdigest(),
            'backendJarSha256':hashlib.sha256((ROOT/'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar').read_bytes()).hexdigest(),
            'operationSourceSha256':{f:hashlib.sha256((ROOT/f).read_bytes()).hexdigest() for f in files},
            'regression':{'h2':186,'mysql':186,'newBackendChecks':6,'ledgerUnitChecks':13,
                          'workerBrowserGroups':3,'originalErasureBrowserGroups':4,'apiPreparationGroups':2,
                          'workerRecoveryChecks':7,'preErasureRecoveryChecks':14,'migrationChecks':7,'failed':0,
                          'scope':'Seven selected backend classes and isolated local operations; not full or formal acceptance'},
            'requirements':{'complete':8,'partial':71,'pending':51},
            'formalAcceptance':{'passed':42,'notExecuted':348,'newlyPassed':0},
            'outbox':{'transactional':True,'automaticLocalExport':True,'persistedBackoff':True,
                      'currentStorageHealth':True,'authorizedReceiptAndRetry':True,'asynchronousLossWindow':True},
            'build':{'backend':'passed','frontend':'passed','mainBundleKB':size,'bundleSizeWarning':True},
            'localServices':health,'originalInputsSha256':'unchanged','externalModelCalls':False,'cloudDeployment':False,
            'limits':['Independent external failure domain and immutable latest checkpoint proof pending.',
                      'Async commit-to-export window remains; no zero-RPO guarantee.',
                      'Production restore, multi-node fencing, external alerts and privileged tamper evidence pending.',
                      'Full ledger verification/export performance and snapshot retention need scale validation.',
                      'REQ-030 original formal cases and independent auditor access not newly accepted.']}
    (EVIDENCE/'ledger-worker-verification.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    print('Round79:186/186 backend,13 ledger,7 browser groups,7 worker recovery,14 old-backup recovery and7 migration checks verified.')

if __name__=='__main__':
    main()
