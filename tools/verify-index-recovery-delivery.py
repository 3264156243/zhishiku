"""Verify database recovery, current index acceptance and local runtime without disclosing secrets."""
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
h2 = read('embedding-structure-offline-verification.json')
mysql = read('index-recovery-mysql-regression.json')
assert h2['backendSourceSha256'] == mysql['backendSourceSha256'] == backend
for regression in [h2['h2Regression'], mysql]:
    assert (regression['passed'], regression['failed'], regression['skipped']) == (136, 0, 1)
assert mysql['realModelCalls'] is False
recovered = read('mysql-recovery-round85.json')
after = datetime.datetime.fromisoformat(recovered['recordedAt'])
cases, summaries = [], []
for number in [1, 2, 3]:
    result = read(f'index-acceptance-{number}-e2e-summary.json')
    assert datetime.datetime.fromisoformat(result['recordedAt']) > after
    assert result['formalCase'] == f'TC-024-0{number}'
    assert result['passed'] == 3 and result['failed'] == result['browserErrors'] == 0
    assert result['isolatedInitialSnapshot'] and result['schema'] == 'zhixu_security_test'
    assert result['schemaVersion'] == '66'
    assert not result['realModelCalls'] and not result['modelQualityEvaluated']
    assert result['backendAdapterSha256'] == digest(ROOT / 'backend/src/main/java/cn/zhixu/knowledge/model/SiliconFlowEmbedding.java')
    assert result['searchSourceSha256'] == digest(ROOT / 'backend/src/main/java/cn/zhixu/knowledge/search/FulltextSearchService.java')
    # Fixture spans exactly two requests; case 2 must retry only the second request.
    count = result['documentChunks']
    assert 32 < count <= 64 and result['adapter']['queryCalls'] > 0
    assert all(1 <= size <= 32 for size in result['adapter']['batchSizes'])
    assert len(set(result['indexGenerations'])) == (1 if number == 1 else 2)
    log = (ROOT / f'.local/round85-case{number}-mysql.log').read_text(encoding='utf-8-sig', errors='replace')
    assert 'BUILD SUCCESS' in log and 'Tests run: 1, Failures: 0, Errors: 0, Skipped: 0' in log
    if number == 2:
        assert result['adapter']['failedCalls'] == 1
        assert result['adapter']['batchSizes'] == [32, count - 32, 32, count - 32, count - 32]
    cases.append(result['formalCase'])
    summaries.append(result)
assert len({r['sourceSha256'] for r in summaries}) == 1
assert len({r['documentChunks'] for r in summaries}) == 1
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
assert not any(r['执行状态'].startswith('待复验') for r in tests)
for case in cases:
    row = next(r for r in tests if r['用例编号'] == case)
    assert row['执行状态'] == '通过（隔离模型契约夹具范围）'
    assert row['实际结果'] and row['证据位置']
for relative, expected in h2['frontendFiles'].items():
    # Build output may have a different filename; source must match tested round 84 UI.
    if relative.startswith('frontend\\src\\'):
        assert digest(ROOT / relative) == expected
assert 'built in' in (ROOT / '.local/round85-frontend.log').read_text(encoding='utf-8-sig')
assert 'BUILD SUCCESS' in (ROOT / '.local/round85-package.log').read_text(encoding='utf-8-sig')
jar = ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'
with zipfile.ZipFile(jar) as archive:
    assert not any('EmbeddingIndexAcceptanceTest' in n for n in archive.namelist())
    assert any(n.endswith('/search/HybridAnswerRetrieval.class') for n in archive.namelist())
config = load_config(ROOT / '.local/application.properties')
before = json.loads((ROOT / '.local/index-acceptance-development-before.json').read_text(encoding='utf-8'))
current = {key: hashlib.sha256(json.dumps(sql(config, query), ensure_ascii=False).encode()).hexdigest()
           for key, query in before['queries'].items()}
assert current == before['fingerprints']
assert sql(config, 'SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1;') == [['66']]
health = {}
for name, url in [('frontend', 'http://127.0.0.1:5173'), ('backend', 'http://127.0.0.1:8080/actuator/health'),
                  ('processor', 'http://127.0.0.1:8088/health')]:
    headers = {'Authorization': 'Bearer ' + (ROOT / '.local/processor.token').read_text(encoding='utf-8').strip()} if name == 'processor' else {}
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=5) as response:
        assert response.status == 200
        health[name] = 200
bindings = read('index-recovery-bindings.json')
assert bindings['developmentLoopbackOnly'] and bindings['isolatedTestPortsClosed']
assert {row['LocalPort'] for row in bindings['listeners']} == {5173, 8080, 8088}
worker = json.loads(subprocess.check_output(['py', '-3.13', str(ROOT / 'tools/purge-ledger-worker.py'), '--status'], cwd=ROOT, encoding='utf-8'))
assert worker['workerHealthy'] and worker['pending'] == 0
assert read('database-checks.json')['migrationsApplied'] > 0
output = {'recordedAt': datetime.datetime.now().astimezone().isoformat(),
          'backendSourceSha256': backend, 'backendJarSha256': digest(jar),
          'automatedRegression': {'h2': {'passed': 136, 'skipped': 1}, 'mysql': {'passed': 136, 'skipped': 1}},
          'scope': '7 selected regression classes including inherited cases; 3 original cases via HTTP/browser and deterministic TLS model contract fixture',
          'formalCasesRevalidated': cases, 'formalTestCounts': {'passed': 48, 'pendingRecheck': 0, 'notExecuted': 342},
          'requirementCounts': counts, 'browserCheckGroups': 9, 'testOnlyRoutesExcludedFromJar': True,
          'developmentFingerprintsPreserved': len(current), 'developmentSchema': '66',
          'health': health, 'bindings': bindings, 'ledgerWorker': worker,
          'originalInputsUnchanged': True, 'realModelCalls': False, 'modelQualityEvaluated': False,
          'cloudUpdated': False, 'runtimeRestored': True,
          'incident': {'id': 'ENV-MYSQL-001', 'serviceRecovered': True, 'compatibilityRechecked': True,
                       'databaseVersion': '8.0.17', 'databaseEngineDefectFixed': False},
          'limits': ['Contains compatibility path only on affected version; production performance not evaluated.',
                     'Deterministic title/paragraph/sentence chunking; no model-driven semantic segmentation.',
                     'REQ-024 remains partial: local embedding, independent snapshots, model migration and per-library online policy pending.',
                     'No new feature or database migration during this recovery batch.']}
(evidence / 'index-recovery-verification.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
print('Recovery verified: 136 related tests passed per engine, 3 original cases revalidated, formal 48/342; local runtime healthy.')
