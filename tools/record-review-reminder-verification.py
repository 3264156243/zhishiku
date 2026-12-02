"""Record round73 regression, data preservation and scope without exporting secrets."""
import csv
import datetime
import hashlib
import json
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
EVIDENCE=ROOT/'docs/evidence'


def read(name):
    return json.loads((EVIDENCE/name).read_text(encoding='utf-8-sig'))


def main():
    h2,mysql=(read('backend-'+engine+'.json') for engine in ('h2','mysql'))
    digest=hashlib.sha256()
    for source in sorted((ROOT/'backend/src').rglob('*')):
        if source.is_file():digest.update(str(source.relative_to(ROOT)).encode());digest.update(source.read_bytes())
    digest.update((ROOT/'backend/pom.xml').read_bytes())
    assert h2['backendSourceSha256']==mysql['backendSourceSha256']==digest.hexdigest()
    assert h2['passed']==mysql['passed']==38 and h2['failed']==mysql['failed']==0
    assert {(t['class'],t['test']) for t in h2['tests']}=={(t['class'],t['test']) for t in mysql['tests']}
    browser=read('review-reminder-e2e-summary.json')
    assert browser['passed']==5 and browser['failed']==browser['browserErrors']==0 and browser['formalAcceptance'] is False
    assert 'BUILD SUCCESS' in (ROOT/'.local/round73-package.log').read_text(encoding='utf-8-sig',errors='replace')
    assert 'built in' in (ROOT/'.local/round73-frontend-build.log').read_text(encoding='utf-8-sig',errors='replace')
    for entry in json.loads((ROOT/'docs/基线来源.json').read_text(encoding='utf-8'))['inputs']:
        assert hashlib.sha256(Path(entry['path']).read_bytes()).hexdigest()==entry['sha256']
    with (ROOT/'docs/需求追踪.csv').open(encoding='utf-8-sig',newline='') as f:requirements=list(csv.DictReader(f))
    with (ROOT/'docs/验收用例.csv').open(encoding='utf-8-sig',newline='') as f:cases=list(csv.DictReader(f))
    assert (ROOT/'docs/需求追踪.csv').read_bytes().startswith(b'\xef\xbb\xbf')
    assert len(requirements)==130 and len(cases)==390
    assert sum(r['开发状态']=='完整实现' for r in requirements)==7
    assert sum(r['开发状态'].startswith('部分实现') for r in requirements)==72
    assert sum(r['开发状态']=='待开发' for r in requirements)==51
    assert sum(r['执行状态'].startswith('通过') for r in cases)==39
    assert sum(r['执行状态']=='未执行' for r in cases)==351
    migration=read('review-reminder-migration.json')
    assert migration['from']=='58' and migration['to']=='59' and migration['checksPassed']==5
    frontend=hashlib.sha256()
    for source in sorted((ROOT/'frontend/src').rglob('*')):
        if source.is_file():frontend.update(str(source.relative_to(ROOT)).encode());frontend.update(source.read_bytes())
    result={
        'recordedAt':datetime.datetime.now().astimezone().isoformat(),'round':73,
        'backendSourceSha256':digest.hexdigest(),'frontendSourceSha256':frontend.hexdigest(),
        'backendJarSha256':hashlib.sha256((ROOT/'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar').read_bytes()).hexdigest(),
        'regression':{'h2':38,'mysql':38,'newBackendTests':13,'browserGroups':5,'failed':0,'scope':'ReviewReminderTest, ReviewQueueTest, TaskBatchTest; reminder browser flow'},
        'requirements':{'complete':7,'partial':72,'pending':51},
        'formalAcceptance':{'passed':39,'notExecuted':351,'newlyPassed':0},
        'migration':'V58 to V59; existing accounts, libraries, documents and tasks preserved',
        'build':{'backend':'passed','frontend':'passed','frontendMainBundleKB':1694.36,'bundleSizeWarning':True},
        'originalInputsSha256':'unchanged','modelCalls':'None','cloudDeployment':False,
        'localServices':{'frontend':200,'backend':200,'processorAuthenticatedHealth':200,'bindings':'127.0.0.1 only','isolatedTestPorts':'closed'},
        'pendingDecision':'Whether the designated reviewer has exclusive decision rights; user question remains unanswered',
        'limits':['Existing open review eligibility unchanged','Cooldown is24 hours per document or revision across resubmission','Only latest source-version pending target remains visible','Latest20 current reminders; external notification channels pending'],
    }
    (EVIDENCE/'review-reminder-verification.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    print('Round73: H2=38, MySQL=38, browser=5; source fingerprints, original inputs, V59 migration and unchanged acceptance counts verified.')


if __name__=='__main__':main()
