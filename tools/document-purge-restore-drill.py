"""Recover destruction receipts/markers and retry state only in the disposable schema."""
import datetime,importlib.util,json,socket,subprocess,time,urllib.request,uuid
from pathlib import Path
from project_data import ROOT,audit,backup,load_config,sql

def main():
 config_path=ROOT/'.local/e2e.properties';config=load_config(config_path);assert config['_schema']=='zhixu_security_test'
 with socket.socket() as probe:assert probe.connect_ex(('127.0.0.1',8081))!=0
 f=json.loads((ROOT/'.local/document-purge-fixture.json').read_text(encoding='utf-8'));doc=int(f['document']);external=int(f['external']);assert doc>0 and external>0
 # Retry of a physically absent file is a supported crash-recovery state.
 sql(config,f"UPDATE purge_object_cleanup SET state='PENDING',completed_at=NULL,next_attempt_at=CURRENT_TIMESTAMP(6),last_code='STORAGE_UNAVAILABLE' WHERE document_id={external};")
 queries=['SELECT * FROM document_purge ORDER BY document_id;','SELECT * FROM purge_object_cleanup ORDER BY document_id,object_key;',"SELECT * FROM audit_event WHERE action LIKE '%PURGE%' OR action='DOCUMENT_PERMANENTLY_ERASED' ORDER BY id;"]
 before=[sql(config,q) for q in queries];assert all(before)
 dev=load_config(ROOT/'.local/application.properties');dev_query='SELECT id,version,sha256,deleted_at FROM knowledge_document ORDER BY id;';dev_before=sql(dev,dev_query)
 suffix=uuid.uuid4().hex;snapshot=ROOT/'.local/backups'/('document_purge_'+suffix);manifest=backup(config,snapshot);assert audit(config)['valid']
 assert any(o['bytes']>262144 for o in manifest['objects'])
 sql(config,f"DELETE FROM document_purge; UPDATE knowledge_document SET deleted_at=NULL,content='mutated',original_data=X'31' WHERE id={doc}; DELETE FROM audit_event WHERE action LIKE '%PURGE%' OR action='DOCUMENT_PERMANENTLY_ERASED';")
 spec=importlib.util.spec_from_file_location('purge_restore',ROOT/'tools/restore-test.py');module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
 destination=ROOT/'.local/restore-drill'/('document_purge_'+suffix);restored=module.restore(snapshot,config_path,destination)
 assert [sql(config,q) for q in queries]==before
 assert sql(config,f'SELECT LENGTH(content),LENGTH(original_data),byte_size FROM knowledge_document WHERE id={doc};')==[['0','0','0']]
 assert audit(load_config(restored['config']))['valid']
 log=(destination/'backend.log').open('wb');process=None
 try:
  process=subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe','-Dfile.encoding=UTF-8','-jar',str(ROOT/'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),'--server.port=8081','--knowledge.tasks.enabled=false','--knowledge.purge.cleanup-enabled=false','--spring.config.import=file:'+Path(restored['config']).as_posix()],cwd=ROOT/'backend',stdout=log,stderr=subprocess.STDOUT,creationflags=subprocess.CREATE_NO_WINDOW)
  for _ in range(90):
   assert process.poll() is None,'Inspect private restored application log'
   try:
    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health',timeout=1) as reply:
     if reply.status==200:break
   except Exception:time.sleep(.5)
  else:raise RuntimeError('Restored application not ready')
  check=subprocess.run([r'C:\Program Files\nodejs\node.exe',str(ROOT/'tools/document-purge-restore-verify.cjs')],cwd=ROOT,capture_output=True,timeout=45);(destination/'verification.log').write_bytes(check.stdout+check.stderr);assert check.returncode==0,'Inspect private restored verification log'
 finally:
  if process and process.poll() is None:process.terminate();process.wait(timeout=30)
  log.close()
 assert sql(dev,dev_query)==dev_before
 result={'recordedAt':datetime.datetime.now().astimezone().isoformat(),'schema':'zhixu_security_test','checksPassed':6,'destructionReceiptsMarkersQueuesAudit':'mutated then restored exactly','restoredObjects':len(manifest['objects']),'unrelatedOriginalOver256KiB':'exact SHA verified through restored application','restoredApplication':'content remains unavailable; restore410; pending absent-object retry completes; quota and freeze audit preserved','developmentDocuments':'unchanged','limit':'This restores a post-destruction snapshot; reapplying deletion ledger to older backups remains pending.'}
 (ROOT/'docs/evidence/document-purge-restore-summary.json').write_text(json.dumps(result,indent=2),encoding='utf-8');print('Destruction recovery:6 checks passed, including an unrelated original over256KiB.')

if __name__=='__main__':main()
