"""Reconcile original-case evidence, selected regression, source, data and running local services."""
import csv
import datetime
import hashlib
import io
import json
import subprocess
import urllib.request
import zipfile
from pathlib import Path
from project_data import ROOT, load_config, sql

evidence = ROOT / 'docs/evidence'
def read(name):
    return json.loads((evidence / name).read_text(encoding='utf-8-sig'))
def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()

fingerprint = hashlib.sha256()
for path in sorted((ROOT / 'backend/src').rglob('*')):
    if path.is_file():
        fingerprint.update(str(path.relative_to(ROOT)).encode())
        fingerprint.update(path.read_bytes())
fingerprint.update((ROOT / 'backend/pom.xml').read_bytes())
backend = fingerprint.hexdigest()
for engine in ['h2', 'mysql']:
    result = read(f'index-acceptance-regression-{engine}.json')
    assert (result['passed'], result['failed'], result['skipped']) == (105, 0, 1)
    assert result['backendSourceSha256'] == backend and not result['realModelCalls']
cases = []
for number in [1, 2, 3]:
    result = read(f'index-acceptance-{number}-e2e-summary.json')
    assert result['formalCase'] == f'TC-024-0{number}' and result['passed'] == 3 and result['failed'] == 0
    assert result['isolatedInitialSnapshot'] and result['schema'] == 'zhixu_security_test'
    assert result['browserErrors'] == 0 and not result['realModelCalls'] and not result['modelQualityEvaluated']
    assert result['backendAdapterSha256'] == digest(ROOT / 'backend/src/main/java/cn/zhixu/knowledge/model/SiliconFlowEmbedding.java')
    assert result['searchSourceSha256'] == digest(ROOT / 'backend/src/main/java/cn/zhixu/knowledge/search/FulltextSearchService.java')
    assert result['documentChunks'] == 44 and result['adapter']['queryCalls'] > 0
    assert all(1 <= size <= 32 for size in result['adapter']['batchSizes'])
    assert len(result['indexGenerations']) == (1 if number == 1 else 2)
    log = (ROOT / f'.local/round83-case{number}-mysql.log').read_text(encoding='utf-8-sig', errors='replace')
    assert 'BUILD SUCCESS' in log and 'Tests run: 1, Failures: 0, Errors: 0, Skipped: 0' in log
    if number == 2:
        assert result['adapter']['failedCalls'] == 1 and result['adapter']['batchSizes'] == [32, 12, 32, 12, 12]
    cases.append(result['formalCase'])
for item in read('../基线来源.json')['inputs']:
    assert digest(item['path']) == item['sha256']
tables = {}
for name in ['需求追踪.csv', '验收用例.csv']:
    raw = (ROOT / 'docs' / name).read_bytes()
    assert raw.startswith(b'\xef\xbb\xbf')
    tables[name] = list(csv.DictReader(io.StringIO(raw.decode('utf-8-sig'))))
requirements, tests = tables['需求追踪.csv'], tables['验收用例.csv']
counts = {'complete': sum(r['开发状态'] == '完整实现' for r in requirements),
          'partial': sum(r['开发状态'].startswith('部分') for r in requirements),
          'pending': sum(r['开发状态'] == '待开发' for r in requirements)}
assert len(requirements) == 130 and counts == {'complete': 9, 'partial': 70, 'pending': 51}
assert len(tests) == 390 and sum(r['执行状态'].startswith('通过') for r in tests) == 48
assert sum(r['执行状态'] == '未执行' for r in tests) == 342
for case in cases:
    row = next(r for r in tests if r['用例编号'] == case)
    assert row['执行状态'] == '通过（隔离模型契约夹具范围）' and row['实际结果'] and row['证据位置']
scope = next(r for r in requirements if r['需求编号'] == 'REQ-024')
assert scope['开发状态'].startswith('部分') and '本地' in scope['限制说明']

# The compatibility notice is the only frontend change this round.
previous = read('embedding-batch-verification.json')
for relative, expected in previous['sourceFingerprints'].items():
    if relative.startswith('frontend/src/') and relative != 'frontend/src/pages/Search.tsx':
        assert digest(ROOT / relative) == expected
assert 'built in' in (ROOT / '.local/round83-frontend.log').read_text(encoding='utf-8-sig')
assert 'BUILD SUCCESS' in (ROOT / '.local/round83-package.log').read_text(encoding='utf-8-sig')
jar = ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'
with zipfile.ZipFile(jar) as archive:
    assert not any('EmbeddingIndexAcceptanceTest' in name for name in archive.namelist())
    assert any(name.endswith('/model/SiliconFlowEmbedding.class') for name in archive.namelist())

config = load_config(ROOT / '.local/application.properties')
before = json.loads((ROOT / '.local/index-acceptance-development-before.json').read_text(encoding='utf-8'))
current = {key: hashlib.sha256(json.dumps(sql(config, query), ensure_ascii=False).encode()).hexdigest()
           for key, query in before['queries'].items()}
assert current == before['fingerprints']
assert sql(config, 'SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1;') == [['66']]
for table in ['embedding_job', 'embedding_job_stage', 'embedding_update_policy']:
    assert sql(config, f'SELECT COUNT(*) FROM {table};') == [['0']]
health = {}
for name, url in [('frontend', 'http://127.0.0.1:5173'), ('backend', 'http://127.0.0.1:8080/actuator/health'),
                  ('processor', 'http://127.0.0.1:8088/health')]:
    headers = {'Authorization': 'Bearer ' + (ROOT / '.local/processor.token').read_text(encoding='utf-8').strip()} if name == 'processor' else {}
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=5) as response:
        assert response.status == 200
        health[name] = 200
bindings = read('index-acceptance-bindings.json')
assert bindings['developmentLoopbackOnly'] and bindings['isolatedTestPortsClosed']
assert {row['LocalPort'] for row in bindings['listeners']} == {5173, 8080, 8088}
worker = json.loads(subprocess.check_output(['py', '-3.13', str(ROOT / 'tools/purge-ledger-worker.py'), '--status'], cwd=ROOT, encoding='utf-8'))
assert worker['workerHealthy'] and worker['pending'] == 0
assert read('database-checks.json')['migrationsApplied'] > 0
source_files = {}
for folder in ['backend/src', 'frontend/src', 'tools']:
    for path in sorted((ROOT / folder).rglob('*')):
        if path.is_file() and path.suffix in {'.java', '.sql', '.ts', '.tsx', '.css', '.py', '.ps1', '.cjs'}:
            source_files[path.relative_to(ROOT).as_posix()] = digest(path)
output = {'recordedAt': datetime.datetime.now().astimezone().isoformat(), 'backendSourceSha256': backend,
          'backendJarSha256': digest(jar), 'automatedRegression': {'h2': {'passed': 105, 'skipped': 1}, 'mysql': {'passed': 105, 'skipped': 1}},
          'scope': '5 selected regression classes including inherited tests; 3 original cases via real HTTP/browser with local TLS contract fixture',
          'formalCasesPassedThisRound': cases, 'formalTestCounts': {'passed': 48, 'notExecuted': 342},
          'requirementCounts': counts, 'browserCheckGroups': 9, 'testOnlyRoutesExcludedFromJar': True,
          'developmentDataFingerprintsPreserved': len(current), 'developmentSchema': '66', 'frontendChanges': ['Search.tsx compatibility label'],
          'health': health, 'bindings': bindings, 'ledgerWorker': worker, 'originalInputsUnchanged': True,
          'realModelCalls': False, 'modelQualityEvaluated': False, 'cloudUpdated': False, 'sourceFingerprints': source_files,
          'limits': ['REQ-024 remains partial: local model deployment, configurable title/semantic splitting, model migration and independent snapshots pending.',
                     'Fault tests use an isolated deterministic TLS model fixture and a scheduled production runner; other schedulers are disabled.',
                     'Two index generations use the same content revision; stale content remains excluded by current authorization rules.',
                     'Controlled pilot capacity only; no production load, cluster, model quality or full restore drill this round.']}
(evidence / 'index-acceptance-verification.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
print('Round 83 verified: 3 scoped original cases, 48/342 formal cases, 9/70/51 requirements, healthy local runtime.')
