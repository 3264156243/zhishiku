"""Record verified offline work while MySQL is stopped; never claim successful runtime checks."""
import csv
import datetime
import hashlib
import io
import json
import subprocess
import zipfile
from pathlib import Path
from project_data import ROOT

evidence = ROOT / 'docs/evidence'
def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()
fingerprint = hashlib.sha256()
for path in sorted((ROOT / 'backend/src').rglob('*')):
    if path.is_file():
        fingerprint.update(str(path.relative_to(ROOT)).encode())
        fingerprint.update(path.read_bytes())
fingerprint.update((ROOT / 'backend/pom.xml').read_bytes())
result = json.loads((evidence / 'index-acceptance-regression-h2.json').read_text(encoding='utf-8'))
assert (result['passed'], result['failed'], result['skipped']) == (105, 0, 1)
assert result['backendSourceSha256'] == fingerprint.hexdigest()
tables = {}
for name in ['需求追踪.csv', '验收用例.csv']:
    raw = (ROOT / 'docs' / name).read_bytes()
    assert raw.startswith(b'\xef\xbb\xbf')
    tables[name] = list(csv.DictReader(io.StringIO(raw.decode('utf-8-sig'))))
reqs, tests = tables['需求追踪.csv'], tables['验收用例.csv']
counts = {'complete': sum(r['开发状态'] == '完整实现' for r in reqs),
          'partial': sum(r['开发状态'].startswith('部分') for r in reqs),
          'pending': sum(r['开发状态'] == '待开发' for r in reqs)}
assert len(reqs) == 130 and counts == {'complete': 9, 'partial': 70, 'pending': 51}
assert len(tests) == 390
assert sum(r['执行状态'].startswith('通过') for r in tests) == 45
assert sum(r['执行状态'].startswith('待复验') for r in tests) == 3
assert sum(r['执行状态'] == '未执行' for r in tests) == 342
base = json.loads((ROOT / 'docs/基线来源.json').read_text(encoding='utf-8-sig'))
for item in base['inputs']:
    assert digest(item['path']) == item['sha256']
for number in [1, 2, 3]:
    case = json.loads((evidence / f'index-acceptance-{number}-e2e-summary.json').read_text(encoding='utf-8'))
    assert case['passed'] == 3 and case['failed'] == 0 and case['browserErrors'] == 0
    assert case['realModelCalls'] is False
assert 'BUILD SUCCESS' in (ROOT / '.local/round83-package.log').read_text(encoding='utf-8-sig')
assert 'built in' in (ROOT / '.local/round83-frontend.log').read_text(encoding='utf-8-sig')
jar = ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'
with zipfile.ZipFile(jar) as archive:
    assert not any('EmbeddingIndexAcceptanceTest' in name for name in archive.namelist())
service = subprocess.check_output(['powershell', '-NoProfile', '-Command', '(Get-Service MySQL80).Status.ToString()'], encoding='utf-8').strip()
assert service == 'Stopped', 'Database is available again: use the full revalidation flow instead.'
output = {'recordedAt': datetime.datetime.now().astimezone().isoformat(),
          'status': 'awaiting_mysql_service_restart', 'backendSourceSha256': fingerprint.hexdigest(),
          'backendJarSha256': digest(jar), 'h2Regression': {'passed': 105, 'failed': 0, 'skipped': 1},
          'frontendBuild': 'passed', 'backendPackage': 'passed', 'testOnlyRoutesExcludedFromJar': True,
          'initialOriginalCasesPassed': ['TC-024-01', 'TC-024-02', 'TC-024-03'],
          'currentOriginalCasesRecheck': 'pending after search compatibility change',
          'formalTestCounts': {'passed': 45, 'pendingRecheck': 3, 'notExecuted': 342},
          'requirementCounts': counts, 'originalInputsUnchanged': True,
          'mysqlRegression': 'interrupted by server assertion; not passed', 'mysqlService': service,
          'runtimeRestored': False, 'developmentDataAfterCheck': 'pending database recovery',
          'incident': {'id': 'ENV-MYSQL-001', 'databaseVersion': '8.0.17',
                       'occurredAt': '2026-11-17T15:32:16+08:00', 'assertion': 'fts0que.cc:3260:ret == 0',
                       'mitigation': 'known affected release uses authorized contains matching, with no MATCH evaluation',
                       'mysqlRecheck': 'pending'},
          'realModelCalls': False, 'cloudUpdated': False}
(evidence / 'index-acceptance-offline-verification.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
print('Offline work verified. MySQL and current original-case revalidation remain pending; no runtime recovery claimed.')
