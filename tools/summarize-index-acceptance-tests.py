"""Summarize the selected lifecycle regression, keeping skipped live-model work explicit."""
import argparse, datetime, hashlib, json, xml.etree.ElementTree as ET
from project_data import ROOT

parser=argparse.ArgumentParser();parser.add_argument('--engine',choices=['h2','mysql'],required=True);args=parser.parse_args()
log=(ROOT/('.local/round83-h2.log' if args.engine=='h2' else '.local/round83-mysql.log')).read_text(encoding='utf-8-sig',errors='replace')
assert 'BUILD SUCCESS' in log
expected='jdbc:h2:mem:hybrid' if args.engine=='h2' else 'jdbc:mysql://127.0.0.1:3306/zhixu_security_test'
assert expected in log
records=[]
allowed={'EmbeddingBatchTest','DocumentPurgeTest','FulltextSearchTest','NoteSubmissionTest','MySqlFulltextCompatibilityTest'}
for path in (ROOT/'backend/target/surefire-reports').glob('TEST-*.xml'):
 suite=ET.parse(path).getroot()
 assert suite.attrib['name'].split('.')[-1] in allowed
 for case in suite.findall('testcase'):
  assert case.find('failure') is None and case.find('error') is None
  skipped=case.find('skipped') is not None
  if skipped:assert case.attrib['name']=='usesTheLiveModelEndToEndForSyntheticDocuments'
  records.append({'class':case.attrib['classname'],'test':case.attrib['name'],'result':'skipped' if skipped else 'passed'})
assert len(records)==106 and sum(r['result']=='skipped' for r in records)==1
fingerprint=hashlib.sha256()
for path in sorted((ROOT/'backend/src').rglob('*')):
 if path.is_file():fingerprint.update(str(path.relative_to(ROOT)).encode());fingerprint.update(path.read_bytes())
fingerprint.update((ROOT/'backend/pom.xml').read_bytes())
result={'recordedAt':datetime.datetime.now().astimezone().isoformat(),'engine':args.engine,'passed':105,'failed':0,'skipped':1,'backendSourceSha256':fingerprint.hexdigest(),'scope':'5 selected classes; includes inherited baseline cases; 13 existing batch/checkpoint scenarios plus 17 existing index-job scenarios; live-model test skipped','realModelCalls':False,'formalAcceptance':False,'tests':records}
(ROOT/f'docs/evidence/index-acceptance-regression-{args.engine}.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
print(args.engine+': 105 passed, 1 live-model test skipped; 13 batch scenarios plus 17 index-job scenarios.')
