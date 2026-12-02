import argparse
import datetime
import hashlib
import json
import xml.etree.ElementTree as ET
from pathlib import Path

parser=argparse.ArgumentParser()
parser.add_argument('--engine',choices=['h2','mysql'],required=True)
args=parser.parse_args()
root=Path(__file__).resolve().parents[1]
log_path=root/('.local/mysql-test.log' if args.engine=='mysql' else '.local/backend-verify.log')
log=log_path.read_text(encoding='utf-8-sig',errors='replace')
expected='jdbc:mysql://127.0.0.1:3306/zhixu_security_test' if args.engine=='mysql' else 'jdbc:h2:mem:security'
assert expected in log and 'BUILD SUCCESS' in log, 'Expected verified engine and successful build missing'
reports=list((root/'backend/target/surefire-reports').glob('TEST-*.xml'))
records=[]
for report in reports:
    suite=ET.parse(report).getroot()
    for case in suite.findall('testcase'):
        result='failed' if case.find('failure') is not None or case.find('error') is not None else 'skipped' if case.find('skipped') is not None else 'passed'
        records.append({'class':case.attrib['classname'],'test':case.attrib['name'],'result':result})
assert records and len({(r['class'],r['test']) for r in records}) == len(records)
assert all(r['result']=='passed' for r in records)
fingerprint=hashlib.sha256()
for source in sorted((root/'backend/src').rglob('*')):
    if source.is_file():fingerprint.update(str(source.relative_to(root)).encode());fingerprint.update(source.read_bytes())
fingerprint.update((root/'backend/pom.xml').read_bytes())
output={'date':datetime.date.today().isoformat(),'recordedAt':datetime.datetime.now().astimezone().isoformat(),'engine':args.engine,'passed':len(records),'failed':0,'skipped':0,'backendSourceSha256':fingerprint.hexdigest(),'scope':'Automated security and consistency regression','tests':records}
(root/'docs/evidence').mkdir(exist_ok=True)
(root/f'docs/evidence/backend-{args.engine}.json').write_text(json.dumps(output,ensure_ascii=False,indent=2),encoding='utf-8')
print(f'{args.engine}: {len(records)} automated tests verified and summarized.')
