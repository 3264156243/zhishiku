"""Summarize selected publication/lifecycle regression; live model quality is excluded."""
import argparse
import datetime
import hashlib
import json
import xml.etree.ElementTree as ET
from project_data import ROOT

parser = argparse.ArgumentParser()
parser.add_argument('--engine', choices=['h2', 'mysql'], required=True)
args = parser.parse_args()
log = (ROOT / f'.local/round86-{args.engine}.log').read_text(encoding='utf-8-sig', errors='replace')
assert 'BUILD SUCCESS' in log
assert ('jdbc:h2:mem:' if args.engine == 'h2' else 'jdbc:mysql://127.0.0.1:3306/zhixu_security_test') in log
selected = {'CitationPartitionTest', 'EmbeddingPublicationTest', 'DocumentPurgeTest', 'FulltextSearchTest',
            'NoteSubmissionTest', 'MySqlFulltextCompatibilityTest', 'ConversationCitationTest'}
records, found = [], set()
for path in (ROOT / 'backend/target/surefire-reports').glob('TEST-*.xml'):
    suite = ET.parse(path).getroot()
    name = suite.attrib['name'].split('.')[-1]
    assert name in selected
    found.add(name)
    for case in suite.findall('testcase'):
        assert case.find('failure') is None and case.find('error') is None
        skipped = case.find('skipped') is not None
        if skipped:
            assert case.attrib['name'] == 'usesTheLiveModelEndToEndForSyntheticDocuments'
        records.append({'class': case.attrib['classname'], 'test': case.attrib['name'],
                        'result': 'skipped' if skipped else 'passed'})
assert found == selected and len(records) == 144
assert sum(r['result'] == 'skipped' for r in records) == 1
fingerprint = hashlib.sha256()
for path in sorted((ROOT / 'backend/src').rglob('*')):
    if path.is_file():
        fingerprint.update(str(path.relative_to(ROOT)).encode())
        fingerprint.update(path.read_bytes())
fingerprint.update((ROOT / 'backend/pom.xml').read_bytes())
result = {'recordedAt': datetime.datetime.now().astimezone().isoformat(), 'engine': args.engine,
          'passed': 143, 'failed': 0, 'skipped': 1, 'backendSourceSha256': fingerprint.hexdigest(),
          'scope': '7 selected classes; includes inherited cases; 7 new publication scenarios and enhanced purge scenario',
          'realModelCalls': False, 'formalAcceptance': False, 'tests': records}
(ROOT / f'docs/evidence/embedding-publication-regression-{args.engine}.json').write_text(
    json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
print(f'{args.engine}: 143 passed, 1 live-model skipped; includes inherited regression.')
