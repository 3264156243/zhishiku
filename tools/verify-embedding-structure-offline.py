"""Verify round 84 offline evidence without accessing database data or model services."""
import csv
import datetime
import hashlib
import io
import json
import subprocess
import xml.etree.ElementTree as ET
import zipfile
from project_data import ROOT


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


selected = {
    'CitationPartitionTest': 14,
    'EmbeddingStructureTest': 40,
    'DocumentPurgeTest': 38,
    'FulltextSearchTest': 15,
    'NoteSubmissionTest': 14,
    'MySqlFulltextCompatibilityTest': 2,
    'ConversationCitationTest': 14,
}
log_path = ROOT / '.local/round84-h2.log'
log = log_path.read_text(encoding='utf-8-sig', errors='replace')
assert 'BUILD SUCCESS' in log and 'Tests run: 137, Failures: 0, Errors: 0, Skipped: 1' in log
assert 'jdbc:h2:mem:' in log
records, reports = [], {}
for name, count in selected.items():
    candidates = list((ROOT / 'backend/target/surefire-reports').glob(f'TEST-*.{name}.xml'))
    assert len(candidates) == 1, name
    path = candidates[0]
    suite = ET.parse(path).getroot()
    assert f'Running {suite.attrib["name"]}' in log
    assert int(suite.attrib['tests']) == count, (name, suite.attrib['tests'])
    reports[str(path.relative_to(ROOT))] = digest(path)
    for case in suite.findall('testcase'):
        assert case.find('failure') is None and case.find('error') is None
        skipped = case.find('skipped') is not None
        if skipped:
            assert case.attrib['name'] == 'usesTheLiveModelEndToEndForSyntheticDocuments'
        records.append({'class': case.attrib['classname'], 'test': case.attrib['name'],
                        'result': 'skipped' if skipped else 'passed'})
assert len(records) == 137 and sum(r['result'] == 'skipped' for r in records) == 1

fingerprint = hashlib.sha256()
for path in sorted((ROOT / 'backend/src').rglob('*')):
    if path.is_file():
        fingerprint.update(str(path.relative_to(ROOT)).encode())
        fingerprint.update(path.read_bytes())
fingerprint.update((ROOT / 'backend/pom.xml').read_bytes())

tables = {}
for name in ['需求追踪.csv', '验收用例.csv']:
    raw = (ROOT / 'docs' / name).read_bytes()
    assert raw.startswith(b'\xef\xbb\xbf'), name
    tables[name] = list(csv.DictReader(io.StringIO(raw.decode('utf-8-sig'))))
reqs, cases = tables['需求追踪.csv'], tables['验收用例.csv']
counts = {'complete': sum(r['开发状态'] == '完整实现' for r in reqs),
          'partial': sum(r['开发状态'].startswith('部分') for r in reqs),
          'pending': sum(r['开发状态'] == '待开发' for r in reqs)}
assert len(reqs) == 130 and counts == {'complete': 9, 'partial': 70, 'pending': 51}
assert len(cases) == 390
formal = {'passed': sum(r['执行状态'].startswith('通过') for r in cases),
          'pendingRecheck': sum(r['执行状态'].startswith('待复验') for r in cases),
          'notExecuted': sum(r['执行状态'] == '未执行' for r in cases)}
assert formal == {'passed': 45, 'pendingRecheck': 3, 'notExecuted': 342}
base = json.loads((ROOT / 'docs/基线来源.json').read_text(encoding='utf-8-sig'))
from pathlib import Path
for item in base['inputs']:
    assert digest(Path(item['path'])) == item['sha256']

assert 'BUILD SUCCESS' in (ROOT / '.local/round84-package.log').read_text(encoding='utf-8-sig')
assert 'built in' in (ROOT / '.local/round84-frontend.log').read_text(encoding='utf-8-sig')
jar = ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'
with zipfile.ZipFile(jar) as archive:
    assert not any('EmbeddingIndexAcceptanceTest' in n or 'EmbeddingStructureTest' in n
                   for n in archive.namelist())
service = subprocess.check_output(
    ['powershell', '-NoProfile', '-Command', '(Get-Service MySQL80).Status.ToString()'],
    encoding='utf-8').strip()
output = {
    'recordedAt': datetime.datetime.now().astimezone().isoformat(),
    'scope': 'round 84: deterministic structure chunking and task policy binding; offline only',
    'backendSourceSha256': fingerprint.hexdigest(), 'backendJarSha256': digest(jar),
    'frontendFiles': {str(p.relative_to(ROOT)): digest(p) for p in [
        ROOT / 'frontend/src/components/EmbeddingIndex.tsx',
        ROOT / 'frontend/src/pages/ModelConfiguration.tsx', ROOT / 'frontend/dist/index.html']},
    'testReports': reports, 'h2LogSha256': digest(log_path),
    'h2Regression': {'passed': 136, 'failed': 0, 'skipped': 1, 'classes': 7,
                     'newScenarios': 17, 'includesInheritedBaselineCases': True},
    'frontendBuild': 'passed', 'backendPackage': 'passed',
    'testOnlyRoutesExcludedFromJar': True, 'originalInputsUnchanged': True,
    'csvEncoding': 'UTF-8 BOM', 'requirementCounts': counts, 'formalTestCounts': formal,
    'browserVerification': 'pending; database-backed UI unavailable',
    'mysqlService': service, 'mysqlRegression': 'pending ENV-MYSQL-001 recheck',
    'runtimeRestored': False, 'developmentDataAfterCheck': 'pending database recovery',
    'databaseMigrationExecuted': False, 'realModelCalls': False, 'cloudUpdated': False,
    'limitations': ['deterministic boundaries, not model-driven semantic chunking',
                    'deployment configuration only; no per-library online publishing',
                    'existing published indexes not rebuilt automatically',
                    'published policy history, independent snapshots and model migration pending'],
    'tests': records,
}
(ROOT / 'docs/evidence/embedding-structure-offline-verification.json').write_text(
    json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
print('Round 84 verified: 136 H2 passed, 1 live-model skipped; builds passed; MySQL/runtime recheck pending.')
