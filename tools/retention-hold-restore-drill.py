"""Restore hold state and rejected-operation records only in disposable MySQL."""
import datetime
import importlib.util
import json
import socket
import subprocess
import time
import urllib.request
import uuid
from pathlib import Path
from project_data import ROOT, audit, backup, load_config, sql


def main():
    config_path=ROOT/'.local/e2e.properties';config=load_config(config_path)
    assert config['_schema']=='zhixu_security_test'
    with socket.socket() as probe:assert probe.connect_ex(('127.0.0.1',8081))!=0
    fixture=json.loads((ROOT/'.local/retention-hold-fixture.json').read_text(encoding='utf-8'))
    document=int(fixture['document']);assert document>0
    queries=[f'SELECT * FROM document_retention_hold WHERE document_id={document};',f'SELECT * FROM document_retention_event WHERE document_id={document} ORDER BY id;',"SELECT * FROM audit_event WHERE action LIKE 'RETENTION_%' ORDER BY id;"]
    before=[sql(config,q) for q in queries];assert all(before)
    dev=load_config(ROOT/'.local/application.properties');dev_query='SELECT id,version,sha256 FROM knowledge_document ORDER BY id;'
    dev_before=sql(dev,dev_query)
    suffix=uuid.uuid4().hex;snapshot=ROOT/'.local/backups'/('retention_hold_'+suffix)
    manifest=backup(config,snapshot);assert audit(config)['valid']
    sql(config,"UPDATE document_retention_hold SET active=FALSE,reason='mutated'; DELETE FROM document_retention_event; DELETE FROM audit_event WHERE action LIKE 'RETENTION_%';")
    spec=importlib.util.spec_from_file_location('hold_restore',ROOT/'tools/restore-test.py');module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
    destination=ROOT/'.local/restore-drill'/('retention_hold_'+suffix)
    restored=module.restore(snapshot,config_path,destination)
    assert [sql(config,q) for q in queries]==before
    assert audit(load_config(restored['config']))['valid']
    log=(destination/'backend.log').open('wb');process=None
    try:
        process=subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe','-Dfile.encoding=UTF-8','-jar',str(ROOT/'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),'--server.port=8081','--spring.config.import=file:'+Path(restored['config']).as_posix()],cwd=ROOT/'backend',stdout=log,stderr=subprocess.STDOUT,creationflags=subprocess.CREATE_NO_WINDOW)
        for _ in range(90):
            assert process.poll() is None,'Inspect private restored application log'
            try:
                with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health',timeout=1) as reply:
                    if reply.status==200:break
            except Exception:time.sleep(.5)
        else:raise RuntimeError('Restored application not ready')
        check=subprocess.run([r'C:\Program Files\nodejs\node.exe',str(ROOT/'tools/retention-hold-restore-verify.cjs')],cwd=ROOT,capture_output=True,timeout=45)
        (destination/'application-verification.log').write_bytes(check.stdout+check.stderr)
        assert check.returncode==0,'Inspect private restored application verification log'
    finally:
        if process and process.poll() is None:process.terminate();process.wait(timeout=30)
        log.close()
    assert sql(dev,dev_query)==dev_before
    result={'recordedAt':datetime.datetime.now().astimezone().isoformat(),'schema':'zhixu_security_test','checksPassed':5,'databaseAndOriginalSnapshot':'verified; small text originals stored inline in SQL','holdStateReasonsEventsAndAudit':'mutated then restored exactly','restoredOriginalObjects':len(manifest['objects']),'restoredApplication':'authenticated cleanup rejected with409; current content, exact original download and quota preserved','developmentDocuments':'unchanged'}
    (ROOT/'docs/evidence/retention-hold-restore-summary.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    print('Retention hold restoration: 5 checks passed; development data unchanged.')


if __name__=='__main__':main()
