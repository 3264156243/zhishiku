"""Verify this round's evidence and current local runtime without exposing configuration secrets."""
import csv, datetime, hashlib, io, json, subprocess, urllib.request
from pathlib import Path
from project_data import ROOT, load_config, sql

evidence=ROOT/'docs/evidence'
def read(name):return json.loads((evidence/name).read_text(encoding='utf-8'))
fingerprint=hashlib.sha256()
for p in sorted((ROOT/'backend/src').rglob('*')):
 if p.is_file():fingerprint.update(str(p.relative_to(ROOT)).encode());fingerprint.update(p.read_bytes())
fingerprint.update((ROOT/'backend/pom.xml').read_bytes())
backend=fingerprint.hexdigest()
for engine in ['h2','mysql']:
 result=read(f'embedding-jobs-{engine}.json')
 assert result['passed']==89 and result['failed']==0 and result['skipped']==1 and result['backendSourceSha256']==backend
web=read('embedding-jobs-e2e-summary.json')
assert web['passed']==5 and web['failed']==0 and web['browserErrors']==0 and web['realModelCalls']==False and web['runnerDisabled']
assert web['backendJarSha256']==hashlib.sha256((ROOT/'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar').read_bytes()).hexdigest()
assert web['frontendComponentSha256']==hashlib.sha256((ROOT/'frontend/src/components/EmbeddingIndex.tsx').read_bytes()).hexdigest()
assert read('embedding-jobs-migration.json')['checksPassed']==7
base=json.loads((ROOT/'docs/基线来源.json').read_text(encoding='utf-8-sig'))
for item in base['inputs']:assert hashlib.sha256(Path(item['path']).read_bytes()).hexdigest()==item['sha256']
tables={}
for name in ['需求追踪.csv','验收用例.csv']:
 raw=(ROOT/'docs'/name).read_bytes();assert raw.startswith(b'\xef\xbb\xbf')
 tables[name]=list(csv.DictReader(io.StringIO(raw.decode('utf-8-sig'))))
rows=tables['需求追踪.csv'];cases=tables['验收用例.csv']
counts={'complete':sum(r['开发状态']=='完整实现' for r in rows),'partial':sum(r['开发状态'].startswith('部分') for r in rows),'pending':sum(r['开发状态']=='待开发' for r in rows)}
assert len(rows)==130 and counts=={'complete':9,'partial':70,'pending':51}
assert len(cases)==390 and sum(r['执行状态'].startswith('通过') for r in cases)==45
assert all(r['系统验收状态']=='未执行' for r in rows if r['需求编号'] in {'REQ-024','REQ-089','REQ-123'})
config=load_config(ROOT/'.local/application.properties')
assert sql(config,'SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1;')==[['65']]
assert sql(config,'SELECT COUNT(*) FROM embedding_job;')==[['0']]
assert sql(config,'SELECT COUNT(*) FROM embedding_update_policy;')==[['0']]
health={}
for name,url in [('frontend','http://127.0.0.1:5173'),('backend','http://127.0.0.1:8080/actuator/health'),('processor','http://127.0.0.1:8088/health')]:
 headers={'Authorization':'Bearer '+(ROOT/'.local/processor.token').read_text(encoding='utf-8').strip()} if name=='processor' else {}
 with urllib.request.urlopen(urllib.request.Request(url,headers=headers),timeout=5) as response:
  assert response.status==200;health[name]={'url':url,'status':200}
bindings=read('embedding-jobs-bindings.json');assert bindings['developmentLoopbackOnly'] and bindings['isolatedTestPortsClosed']
worker=json.loads(subprocess.check_output(['py','-3.13',str(ROOT/'tools/purge-ledger-worker.py'),'--status'],cwd=ROOT,encoding='utf-8'))
assert worker['workerHealthy'] and worker['pending']==0
assert 'Ran 13 tests' in (ROOT/'.local/round81-ledger.log').read_text(encoding='utf-8-sig')
assert 'BUILD SUCCESS' in (ROOT/'.local/round81-package.log').read_text(encoding='utf-8-sig')
assert 'built in' in (ROOT/'.local/round81-frontend.log').read_text(encoding='utf-8-sig')
files={}
for folder in ['backend/src','frontend/src','tools']:
 for p in sorted((ROOT/folder).rglob('*')):
  if p.is_file() and p.suffix in {'.java','.sql','.ts','.tsx','.css','.py','.ps1','.cjs'}:files[p.relative_to(ROOT).as_posix()]=hashlib.sha256(p.read_bytes()).hexdigest()
output={'recordedAt':datetime.datetime.now().astimezone().isoformat(),'backendSourceSha256':backend,'automatedRegression':{'h2':{'passed':89,'skipped':1},'mysql':{'passed':89,'skipped':1},'scope':'4 selected classes, including inherited cases; 17 new index-job scenarios'},'browserChecks':5,'ledgerTrustChecks':13,'migrationChecks':7,'requirementCounts':counts,'formalTestCounts':{'passed':45,'notExecuted':345},'developmentSchema':'65','automaticPolicies':0,'developmentIndexJobs':0,'health':health,'bindings':bindings,'ledgerWorker':worker,'originalInputsUnchanged':True,'realModelCalls':False,'cloudUpdated':False,'sourceFingerprints':files,'limits':['Controlled pilot only: 32 passages/document and 1024/library.','Latest job per document; full history, unified queue priorities and distributed capacity remain pending.','No real-model quality test or additional original acceptance case executed.','Full backup/restore drill was not repeated this round; ledger trust regression and online erasure integration were checked.']}
(evidence/'embedding-jobs-verification.json').write_text(json.dumps(output,ensure_ascii=False,indent=2),encoding='utf-8')
print('Index-job delivery verified: runtime healthy, original inputs unchanged, counts preserved.')
