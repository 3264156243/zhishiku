"""Summarize scoped migration-preparation regressions; never count these as new formal acceptance cases."""
import argparse
import datetime
import hashlib
import json
import xml.etree.ElementTree as ET
from project_data import ROOT

parser = argparse.ArgumentParser()
parser.add_argument('--engine', choices=['h2', 'mysql'], required=True)
args = parser.parse_args()
log = (ROOT / f'.local/round93-{args.engine}.log').read_text(encoding='utf-8-sig', errors='replace')
assert 'BUILD SUCCESS' in log
assert ('jdbc:h2:mem:' if args.engine == 'h2' else 'jdbc:mysql://127.0.0.1:3306/zhixu_security_test') in log
selected = {'EmbeddingLibrarySwitchTest', 'DocumentPurgeTest', 'FulltextSearchTest', 'ConversationCitationTest', 'model.EmbeddingVectorsTest'}
records, found = [], set()
for name in selected:
    suite = ET.parse(ROOT / f'backend/target/surefire-reports/TEST-cn.zhixu.knowledge.{name}.xml').getroot()
    found.add(suite.attrib['name'].removeprefix('cn.zhixu.knowledge.'))
    for case in suite.findall('testcase'):
        assert case.find('failure') is None and case.find('error') is None
        skipped = case.find('skipped') is not None
        if skipped:
            assert case.attrib['name'] == 'usesTheLiveModelEndToEndForSyntheticDocuments'
        records.append({'class': case.attrib['classname'], 'test': case.attrib['name'], 'result': 'skipped' if skipped else 'passed'})
assert found == selected and len(records) == 201
assert sum(row['result'] == 'skipped' for row in records) == 1
fingerprint = hashlib.sha256()
for path in sorted((ROOT / 'backend/src').rglob('*')):
    if path.is_file():
        fingerprint.update(str(path.relative_to(ROOT)).encode())
        fingerprint.update(path.read_bytes())
fingerprint.update((ROOT / 'backend/pom.xml').read_bytes())
result = {'recordedAt': datetime.datetime.now().astimezone().isoformat(), 'engine': args.engine,
          'passed': 200, 'failed': 0, 'skipped': 1, 'backendSourceSha256': fingerprint.hexdigest(),
          'scope': '5 selected classes including inherited cases; 13 new library switch cases, including inherited migration, profile, snapshot and purge regressions',
          'realModelCalls': False, 'formalAcceptance': False, 'tests': records}
(ROOT / f'docs/evidence/embedding-library-switch-regression-{args.engine}.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
print(f'{args.engine}: 200 passed, 1 live-model skipped; includes inherited regression, 13 new library switch cases.')
