"""Bind round 91 results to current source, database preservation and local runtime."""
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
    result = read(f'embedding-target-regression-{engine}.json')
    assert (result['passed'], result['failed'], result['skipped']) == (176, 0, 1)
    assert result['backendSourceSha256'] == backend and not result['realModelCalls']
    assert len(result['tests']) == 177

for feature, count, service, component in [
    ('embedding-snapshot', 6, 'EmbeddingSnapshotService', 'EmbeddingSnapshots'),
    ('embedding-migration', 4, 'EmbeddingMigrationService', 'EmbeddingMigration'),
]:
    result = read(feature + '-e2e-summary.json')
    assert (result['passed'], result['failed'], result['browserErrors']) == (count, 0, 0)
    assert result['schemaVersion'] == '71'
    assert not result['realModelCalls'] and not result['formalAcceptance']
    assert result['backendSha256'] == digest(ROOT / f'backend/src/main/java/cn/zhixu/knowledge/search/{service}.java')
    assert result['frontendSha256'] == digest(ROOT / f'frontend/src/components/{component}.tsx')
    for size in ['desktop', 'mobile', 'error']:
        assert (ROOT / f'docs/evidence/{feature}-{size}.png').stat().st_size > 1000
assert read('embedding-migration-e2e-summary.json')['actualMigrationExecuted'] is False
original = read('index-acceptance-1-e2e-summary.json')
assert original['formalCase'] == 'TC-024-01' and original['schemaVersion'] == '71'
assert original['passed'] == 3 and original['failed'] == original['browserErrors'] == 0
assert original['documentChunks'] == 44 and not original['realModelCalls']
assert 'BUILD SUCCESS' in (ROOT / '.local/round91-case1-mysql.log').read_text(encoding='utf-8-sig')
for name, expected in [('round91-package.log', 'BUILD SUCCESS'), ('round91-frontend.log', 'built in')]:
    assert expected in (ROOT / '.local' / name).read_text(encoding='utf-8-sig')
assert json.loads((ROOT / '.local/round91-ui-detector.json').read_text(encoding='utf-8-sig')) == []
jar = ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'
with zipfile.ZipFile(jar) as archive:
    names = archive.namelist()
    assert not any('EmbeddingIndexAcceptanceTest' in name or 'EmbeddingMigrationTest' in name for name in names)
    assert any(name.endswith('/db/migration/V71__embedding_target_jobs.sql') for name in names)
    assert any(name.endswith('/search/EmbeddingMigrationService.class') for name in names)
    assert any(name.endswith('/model/EmbeddingProfile.class') for name in names)
    assert any(name.endswith('/model/EmbeddingVectors.class') for name in names)
    assert any(name.endswith('/search/EmbeddingGenerationStore.class') for name in names)
    assert not any('EmbeddingGenerationTest' in name for name in names)
    assert not any('EmbeddingTargetJobTest' in name for name in names)
    assert any(name.endswith('/search/EmbeddingTargetJobs.class') for name in names)
    assert any(name.endswith('/search/EmbeddingTargetRunner.class') for name in names)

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
assert '第九十一轮' in next(row for row in tests if row['用例编号'] == 'TC-024-01')['实际结果']
assert all(row['执行状态'] == '未执行' for row in tests if row['关联需求编号'] == 'REQ-064')
for item in read('../基线来源.json')['inputs']:
    assert digest(Path(item['path'])) == item['sha256']
subprocess.check_call(['py', '-3.13', '-X', 'utf8', str(ROOT / 'tools/test-embedding-target-preservation.py'), '--stage', 'after'], cwd=ROOT)
assert read('embedding-target-preservation.json')['preservedGroups'] == 15
assert read('database-checks.json')['migrationsApplied'] == 71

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
assert read('purge-ledger-restore-summary.json')['checksPassed'] == 18
assert any('V70 target generations' in check for check in read('purge-ledger-restore-summary.json')['checks'])
assert read('purge-ledger-e2e-summary.json')['passed'] == 2
assert 'Ran 13 tests' in (ROOT / '.local/round91-ledger-unit.log').read_text(encoding='utf-8-sig')
target = read('embedding-target-e2e-summary.json')
assert target['passed'] == 4 and target['failed'] == target['browserErrors'] == 0
assert target['schemaVersion'] == '71' and target['candidateChunks'] == 44 and target['activeIndexUnchanged']
assert target['backendSha256'] == digest(ROOT / 'backend/src/main/java/cn/zhixu/knowledge/search/EmbeddingTargetJobs.java')
assert target['frontendSha256'] == digest(ROOT / 'frontend/src/components/EmbeddingTargetBuild.tsx')
assert not target['realModelCalls'] and not target['formalAcceptance']
assert any('V71 candidate job' in c for c in read('purge-ledger-restore-summary.json')['checks'])
output = {'recordedAt': datetime.datetime.now().astimezone().isoformat(), 'backendSourceSha256': backend,
          'backendJarSha256': digest(jar), 'automatedRegression': {'h2': {'passed': 176, 'skipped': 1}, 'mysql': {'passed': 176, 'skipped': 1}},
          'newTargetJobScenarios': 12, 'restoreChecksPassed': 18, 'ledgerUnitPassed': 13, 'browserChecksPassed': {'snapshots': 6, 'migrationPreparation': 4, 'targetBuild': 4},
          'originalCasesRechecked': ['TC-024-01'], 'requirementCounts': counts,
          'formalTestCounts': {'passed': 48, 'notExecuted': 342}, 'frontendBuild': 'passed', 'backendPackage': 'passed',
          'migration': {'from': '70', 'to': '71', 'fingerprintGroupsPreserved': 15, 'schemaChanged': True, 'noAutomaticRebuild': True},
          'health': health, 'ledgerWorker': worker, 'listeners': listeners, 'projectProcessesVerified': 4,
          'isolatedTestPortsClosed': True, 'originalInputsUnchanged': True, 'realModelCalls': False, 'cloudUpdated': False,
          'actualModelMigrationExecuted': False,
          'limits': ['Approved bge-m3/1024 candidate builds only; no cross-model adapter or active-index switch.',
                     'Candidate storage supports up to 4096 dimensions; current adapter and executable target remain 1024 dimensions.',
                     'Local deterministic TLS fixture does not evaluate semantic quality or production capacity.',
                     'Current V71 restore drill uses synthetic target candidates and queued jobs; it does not demonstrate real model generation.',
                     'TC-024-02/03 retain round 89 results; TC-064 remain unexecuted.']}
(ROOT / 'docs/evidence/embedding-target-verification.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
print('Target build verified: 176 passed per engine, 14 browser checks, 18 restore checks, V71 preservation and healthy local runtime.')
