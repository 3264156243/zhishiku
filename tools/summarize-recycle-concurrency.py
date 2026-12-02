"""Extract the actual MySQL contention result; never infer success from source assertions."""
import datetime, hashlib, json
import xml.etree.ElementTree as ET
from pathlib import Path

root=Path(__file__).resolve().parents[1]
summary=json.loads((root/'docs/evidence/backend-mysql.json').read_text(encoding='utf-8'))
test='tc03003QueuedIndexRebuildCannotReviveDeletedDocument'
assert summary['engine']=='mysql' and summary['failed']==0
assert any(r['class']=='cn.zhixu.knowledge.RecycleAcceptanceTest' and r['test']==test and r['result']=='passed' for r in summary['tests'])
suite=ET.parse(root/'backend/target/surefire-reports/TEST-cn.zhixu.knowledge.RecycleAcceptanceTest.xml').getroot()
case=next(c for c in suite.findall('testcase') if c.attrib['name']==test)
assert case.find('failure') is None and case.find('error') is None and case.find('skipped') is None
test_source=root/'backend/src/test/java/cn/zhixu/knowledge/RecycleAcceptanceTest.java'
evidence={'recordedAt':datetime.datetime.now().astimezone().isoformat(),'formalCase':'TC-030-03','passed':True,'engine':'mysql','schema':'zhixu_security_test','test':test,'supplement':'Actual Spring services and authenticated HTTP handlers with a held library transaction and queued rebuild; 20 post-deletion document/library rebuilds and searches. Browser evidence remains separate.','backendSourceSha256':summary['backendSourceSha256'],'testSourceSha256':hashlib.sha256(test_source.read_bytes()).hexdigest()}
(root/'docs/evidence/recycle-concurrency-mysql.json').write_text(json.dumps(evidence,indent=2),encoding='utf-8')
print('Actual MySQL index-contention evidence extracted.')
