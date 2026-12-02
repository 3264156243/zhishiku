"""Bind round 87 evidence to source, isolated tests, preserved development data and runtime."""
import csv
import datetime
import hashlib
import io
import json
import subprocess
import urllib.request
import zipfile
from pathlib import Path
from project_data import ROOT


def read(name):
    return json.loads((ROOT / 'docs/evidence' / name).read_text(encoding='utf-8-sig'))


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


fingerprint = hashlib.sha256()
for path in sorted((ROOT / 'backend/src').rglob('*')):
    if path.is_file():
        fingerprint.update(str(path.relative_to(ROOT)).encode())
        fingerprint.update(path.read_bytes())
fingerprint.update((ROOT / 'backend/pom.xml').read_bytes())
backend = fingerprint.hexdigest()
for engine in ['h2', 'mysql']:
    result = read(f'embedding-snapshot-regression-{engine}.json')
    assert (result['passed'], result['failed'], result['skipped']) == (126, 0, 1)
    assert result['backendSourceSha256'] == backend and not result['realModelCalls']
ui = read('embedding-snapshot-e2e-summary.json')
assert (ui['passed'], ui['failed'], ui['browserErrors']) == (6, 0, 0)
assert ui['schemaVersion'] == '68' and ui['indexedChunks'] == 44
assert not ui['realModelCalls'] and not ui['formalAcceptance']
assert ui['backendSha256'] == digest(ROOT / 'backend/src/main/java/cn/zhixu/knowledge/search/EmbeddingSnapshotService.java')
assert ui['frontendSha256'] == digest(ROOT / 'frontend/src/components/EmbeddingSnapshots.tsx')
original = read('index-acceptance-1-e2e-summary.json')
assert original['formalCase'] == 'TC-024-01' and original['schemaVersion'] == '68'
assert original['passed'] == 3 and original['failed'] == original['browserErrors'] == 0
assert original['documentChunks'] == 44 and not original['realModelCalls']
assert 'BUILD SUCCESS' in (ROOT / '.local/round87-case1-mysql.log').read_text(encoding='utf-8-sig')
restore = read('purge-ledger-restore-summary.json')
assert restore['checksPassed'] == 16
assert any('V68 vector snapshots' in check for check in restore['checks'])
assert read('purge-ledger-e2e-summary.json')['passed'] == 2
assert 'Ran 13 tests' in (ROOT / '.local/round87-ledger-unit.log').read_text(encoding='utf-8-sig')
for name, expected in [('round87-package.log', 'BUILD SUCCESS'), ('round87-frontend.log', 'built in')]:
    assert expected in (ROOT / '.local' / name).read_text(encoding='utf-8-sig')
assert json.loads((ROOT / '.local/round87-ui-detector.json').read_text(encoding='utf-8-sig')) == []
jar = ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'
with zipfile.ZipFile(jar) as archive:
    assert not any('EmbeddingIndexAcceptanceTest' in name or 'EmbeddingSnapshotTest' in name for name in archive.namelist())
    assert any(name.endswith('/db/migration/V68__embedding_index_snapshots.sql') for name in archive.namelist())
tables = {}
for name in ['需求追踪.csv', '验收用例.csv']:
    raw = (ROOT / 'docs' / name).read_bytes()
    assert raw.startswith(b'\xef\xbb\xbf')
    tables[name] = list(csv.DictReader(io.StringIO(raw.decode('utf-8-sig'))))
requirements, tests = tables['需求追踪.csv'], tables['验收用例.csv']
counts = {'complete': sum(row['开发状态'] == '完整实现' for row in requirements),
          'partial': sum(row['开发状态'].startswith('部分') for row in requirements),
          'pending': sum(row['开发状态'] == '待开发' for row in requirements)}
assert len(requirements) == 130 and counts == {'complete': 9, 'partial': 70, 'pending': 51}
assert len(tests) == 390 and sum(row['执行状态'].startswith('通过') for row in tests) == 48
assert sum(row['执行状态'] == '未执行' for row in tests) == 342
assert '第八十七轮' in next(row for row in tests if row['用例编号'] == 'TC-024-01')['实际结果']
for item in read('../基线来源.json')['inputs']:
    assert digest(Path(item['path'])) == item['sha256']
subprocess.check_call(['py', '-3.13', str(ROOT / 'tools/test-embedding-snapshot-migration.py'), '--stage', 'after'], cwd=ROOT)
assert read('embedding-snapshot-migration.json')['preservedGroups'] == 10
assert read('database-checks.json')['migrationsApplied'] == 68
health = {}
for name, url in [('frontend', 'http://127.0.0.1:5173'), ('backend', 'http://127.0.0.1:8080/actuator/health'), ('processor', 'http://127.0.0.1:8088/health')]:
    headers = {'Authorization': 'Bearer ' + (ROOT / '.local/processor.token').read_text(encoding='utf-8').strip()} if name == 'processor' else {}
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=5) as response:
        assert response.status == 200
        health[name] = 200
worker = json.loads(subprocess.check_output(['py', '-3.13', str(ROOT / 'tools/purge-ledger-worker.py'), '--status'], cwd=ROOT, encoding='utf-8'))
assert worker['workerHealthy'] and worker['pending'] == 0
command = "$p=Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue | Where-Object {$_.LocalPort -in @(5173,8080,8088,8081,5174,8089,8849)} | Select-Object LocalAddress,LocalPort; ConvertTo-Json -InputObject @($p) -Compress"
listeners = json.loads(subprocess.check_output(['powershell', '-NoProfile', '-Command', '[Console]::OutputEncoding=[System.Text.UTF8Encoding]::new($false); '+command], encoding='utf-8'))
assert len(listeners) == 3 and {p['LocalPort'] for p in listeners} == {5173, 8080, 8088}
assert all(p['LocalAddress'] == '127.0.0.1' for p in listeners)
for kind, pattern in [('backend', 'knowledge-backend-0.1.0-SNAPSHOT.jar'), ('frontend', 'vite'), ('processor', 'processor/run_server.py'), ('ledger', 'tools/purge-ledger-worker.py')]:
    pid = int((ROOT / f'.local/{kind}.pid').read_text(encoding='utf-8-sig').strip())
    command = f'Get-CimInstance Win32_Process -Filter "ProcessId={pid}" | Select-Object CommandLine | ConvertTo-Json -Compress'
    line = json.loads(subprocess.check_output(['powershell', '-NoProfile', '-Command', '[Console]::OutputEncoding=[System.Text.UTF8Encoding]::new($false); '+command], encoding='utf-8'))['CommandLine'].replace('\\', '/')
    assert str(ROOT).replace('\\', '/').lower() in line.lower() and pattern.lower() in line.lower()
output = {'recordedAt': datetime.datetime.now().astimezone().isoformat(), 'backendSourceSha256': backend,
          'backendJarSha256': digest(jar), 'automatedRegression': {'h2': {'passed': 126, 'skipped': 1}, 'mysql': {'passed': 126, 'skipped': 1}},
          'newSnapshotScenarios': 13, 'browserChecksPassed': 6, 'originalCasesRechecked': ['TC-024-01'],
          'ledgerUnitPassed': 13, 'restoreChecksPassed': 16, 'requirementCounts': counts,
          'formalTestCounts': {'passed': 48, 'notExecuted': 342}, 'frontendBuild': 'passed', 'backendPackage': 'passed',
          'migration': {'from': '67', 'to': '68', 'fingerprintGroupsPreserved': 10, 'noAutomaticSnapshotsOrRebuild': True},
          'health': health, 'ledgerWorker': worker, 'listeners': listeners, 'projectProcessesVerified': 4,
          'isolatedTestPortsClosed': True, 'originalInputsUnchanged': True, 'realModelCalls': False, 'cloudUpdated': False,
          'limits': ['Same-content-revision, same-model database vector copies only; no model/dimension migration.',
                     'No configurable snapshot retention, independent import/export, production capacity or semantic-quality certification.',
                     'Recovery rehearsal is on isolated local MySQL.']}
(ROOT / 'docs/evidence/embedding-snapshot-verification.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
print('Snapshot delivery verified: 126 passed per engine, 6 browser checks, 16 restore checks, V68 preservation and healthy local runtime.')
