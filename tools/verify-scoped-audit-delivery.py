"""Assemble current, non-secret evidence for the lifecycle/audit slice."""
import csv, datetime, hashlib, io, json, subprocess, urllib.request
from pathlib import Path
from project_data import ROOT, load_config, sql

evidence=ROOT/'docs/evidence'
def read(name): return json.loads((evidence/name).read_text(encoding='utf-8'))
def fingerprint():
 h=hashlib.sha256()
 for p in sorted((ROOT/'backend/src').rglob('*')):
  if p.is_file():h.update(str(p.relative_to(ROOT)).encode());h.update(p.read_bytes())
 h.update((ROOT/'backend/pom.xml').read_bytes());return h.hexdigest()

backend=fingerprint()
for engine in ['h2','mysql']:
 result=read('backend-'+engine+'.json');assert result['failed']==0 and result['passed']==211 and result['backendSourceSha256']==backend
cases=[]
for n in [1,2,3]:
 result=read(f'recycle-acceptance-{n}-e2e-summary.json')
 assert result['formalCase']==f'TC-030-0{n}' and result['isolatedInitialSnapshot'] and result['failed']==0 and result['browserErrors']==0
 cases.append(result['formalCase'])
assert read('recycle-concurrency-mysql.json')['passed']
assert read('scoped-audit-migration.json')['checksPassed']==7
base=json.loads((ROOT/'docs/基线来源.json').read_text(encoding='utf-8-sig'))
for item in base['inputs']:assert hashlib.sha256(Path(item['path']).read_bytes()).hexdigest()==item['sha256']
tables={}
for file in ['需求追踪.csv','验收用例.csv']:
 raw=(ROOT/'docs'/file).read_bytes();assert raw.startswith(b'\xef\xbb\xbf')
 tables[file]=list(csv.DictReader(io.StringIO(raw.decode('utf-8-sig'))))
requirements=tables['需求追踪.csv'];tests=tables['验收用例.csv']
counts={'complete':sum(r['开发状态']=='完整实现' for r in requirements),'partial':sum(r['开发状态'].startswith('部分') for r in requirements),'pending':sum(r['开发状态']=='待开发' for r in requirements)}
assert counts=={'complete':9,'partial':70,'pending':51} and len(requirements)==130
assert sum(r['执行状态'].startswith('通过') for r in tests)==45 and len(tests)==390
health={}
for name,url in [('frontend','http://127.0.0.1:5173'),('backend','http://127.0.0.1:8080/actuator/health'),('processor','http://127.0.0.1:8088/health')]:
 headers={'Authorization':'Bearer '+(ROOT/'.local/processor.token').read_text(encoding='utf-8').strip()} if name=='processor' else {}
 with urllib.request.urlopen(urllib.request.Request(url,headers=headers),timeout=5) as response:
  assert response.status==200;health[name]={'status':200,'url':url}
bindings=read('scoped-audit-bindings.json');assert bindings['developmentLoopbackOnly'] and bindings['isolatedTestPortsClosed']
worker=json.loads(subprocess.check_output(['py','-3.13',str(ROOT/'tools/purge-ledger-worker.py'),'--status'],cwd=ROOT,encoding='utf-8'))
assert worker['workerHealthy'] and worker['pending']==0
config=load_config(ROOT/'.local/application.properties');assert sql(config,'SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1;')==[['64']]
assert sql(config,'SELECT COUNT(*) FROM document_purge;')==[['0']]
assert sql(config,'SELECT COUNT(*) FROM account_audit_scope;')==[['0']]
files={}
for folder in ['backend/src','frontend/src','tools']:
 for p in sorted((ROOT/folder).rglob('*')):
  if p.is_file() and (p.suffix in {'.java','.sql','.tsx','.ts','.css','.py','.ps1','.cjs'}):files[p.relative_to(ROOT).as_posix()]=hashlib.sha256(p.read_bytes()).hexdigest()
output={'recordedAt':datetime.datetime.now().astimezone().isoformat(),'backendSourceSha256':backend,'automatedRegression':{'h2':211,'mysql':211,'scope':'8 selected classes including inherited baseline cases; 10 new targeted scenarios'},'formalCases':cases,'requirementCounts':counts,'formalTestCounts':{'passed':45,'notExecuted':345},'developmentSchema':'64','health':health,'ledgerWorker':worker,'bindings':bindings,'sourceFingerprints':files,'originalInputsUnchanged':True,'developmentPurgeRecords':0,'automaticAuditGrants':0,'cloudUpdated':False,'realModelCalls':False,'limits':['Scoped lifecycle audit only; global audit and tamper-resistant storage remain partial.','Old source snapshots stay invalid after recycle/restore; current ACL allows fresh retrieval.','External ledger checkpoints and production recovery remain pending.']}
(evidence/'scoped-audit-verification.json').write_text(json.dumps(output,ensure_ascii=False,indent=2),encoding='utf-8')
print('Lifecycle/audit delivery evidence verified; original inputs unchanged.')
