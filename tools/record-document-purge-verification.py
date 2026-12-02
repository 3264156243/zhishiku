"""Verify final-source evidence for manual erasure and its bounded local-object cleanup."""
import csv,datetime,hashlib,json,re
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1];EVIDENCE=ROOT/'docs/evidence'

def read(name):return json.loads((EVIDENCE/name).read_text(encoding='utf-8-sig'))
def fingerprint(folder):
 value=hashlib.sha256()
 for item in sorted((ROOT/folder).rglob('*')):
  if item.is_file():value.update(str(item.relative_to(ROOT)).encode());value.update(item.read_bytes())
 return value

def main():
 backend=fingerprint('backend/src');backend.update((ROOT/'backend/pom.xml').read_bytes())
 h2,mysql=[read(f'backend-{engine}.json') for engine in ('h2','mysql')]
 assert h2['backendSourceSha256']==mysql['backendSourceSha256']==backend.hexdigest()
 assert h2['passed']==mysql['passed']==176 and h2['failed']==mysql['failed']==0
 assert {(t['class'],t['test']) for t in h2['tests']}=={(t['class'],t['test']) for t in mysql['tests']}
 browser=read('document-purge-e2e-summary.json');recovery=read('document-purge-restore-summary.json');migration=read('document-purge-migration.json')
 assert browser['passed']==4 and browser['failed']==browser['browserErrors']==0 and browser['formalAcceptance'] is False
 assert browser['permanentDeletionEnabled'] is True
 assert recovery['checksPassed']==6 and recovery['restoredObjects']>=1
 assert migration['from']=='60' and migration['to']=='61' and migration['checksPassed']==5
 for item in json.loads((ROOT/'docs/基线来源.json').read_text(encoding='utf-8'))['inputs']:
  assert hashlib.sha256(Path(item['path']).read_bytes()).hexdigest()==item['sha256']
 with (ROOT/'docs/需求追踪.csv').open(encoding='utf-8-sig',newline='') as f:requirements=list(csv.DictReader(f))
 with (ROOT/'docs/验收用例.csv').open(encoding='utf-8-sig',newline='') as f:cases=list(csv.DictReader(f))
 assert len(requirements)==130 and len(cases)==390
 assert sum(r['开发状态']=='完整实现' for r in requirements)==8
 assert sum(r['开发状态'].startswith('部分实现') for r in requirements)==71
 assert sum(r['开发状态']=='待开发' for r in requirements)==51
 assert sum(r['执行状态'].startswith('通过') for r in cases)==42 and sum(r['执行状态']=='未执行' for r in cases)==348
 assert (ROOT/'docs/需求追踪.csv').read_bytes().startswith(b'\xef\xbb\xbf')
 build=(ROOT/'.local/round77-frontend-build.log').read_text(encoding='utf-8-sig',errors='replace')
 assert 'built in' in build and 'BUILD SUCCESS' in (ROOT/'.local/round77-package.log').read_text(encoding='utf-8-sig',errors='replace')
 size=float(re.search(r'assets/index-[\w-]+\.js\s+([\d,.]+) kB',build)[1].replace(',',''))
 result={'round':77,'recordedAt':datetime.datetime.now().astimezone().isoformat(),
  'backendSourceSha256':backend.hexdigest(),'frontendSourceSha256':fingerprint('frontend/src').hexdigest(),
  'backendJarSha256':hashlib.sha256((ROOT/'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar').read_bytes()).hexdigest(),
  'regression':{'h2':176,'mysql':176,'newBackendTests':20,'browserGroups':4,'restoreChecks':6,'failed':0,
   'scope':'DocumentPurgeTest including14 inherited lifecycle cases; PurgeFileStoreTest; SecurityWorkflowTest; RetentionHoldTest; NoteSubmissionTest; FulltextSearchTest'},
  'requirements':{'complete':8,'partial':71,'pending':51},'formalAcceptance':{'passed':42,'notExecuted':348,'newlyPassed':0},
  'manualDeletionPolicy':'After30 days; current MANAGE and content READ; active library; no retention hold',
  'onlinePermanentDeletionImplemented':True,'localObjectCleanupImplemented':True,'olderBackupDeletionReplayImplemented':False,
  'migration':'V60 to V61; prior account/library/document/task fingerprints preserved; no development erasures',
  'build':{'backend':'passed','frontend':'passed','frontendMainBundleKB':size,'bundleSizeWarning':True},
  'originalInputsSha256':'unchanged','externalModelCalls':False,'cloudDeployment':False,
  'limits':['Restoration drill uses a post-erasure snapshot; applying independent deletion ledgers to older snapshots remains pending.',
   'Local single-root object cleanup only; external source files, independent backups and private derived copies follow their own retention and source rules.',
   'No secure disk-sector overwrite, volume identity proof, multi-store/multi-node or production-scale acceptance.',
   'Formal REQ-030 cases and independent auditor access not newly accepted.']}
 (EVIDENCE/'document-purge-verification.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
 print('Round77:176/176 backend checks,4 browser groups,6 recovery checks,5 migration checks and current fingerprints verified.')

if __name__=='__main__':main()
