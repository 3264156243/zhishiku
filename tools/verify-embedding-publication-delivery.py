"""Bind publication delivery evidence to source, migration, scoped acceptance and healthy runtime."""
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


def read(name):
    return json.loads((ROOT / 'docs/evidence' / name).read_text(encoding='utf-8-sig'))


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
    regression = read(f'embedding-publication-regression-{engine}.json')
    assert (regression['passed'], regression['failed'], regression['skipped']) == (143, 0, 1)
    assert regression['backendSourceSha256'] == backend and not regression['realModelCalls']
mysql = read('embedding-publication-regression-mysql.json')
case_summaries = []
for number in [1, 2, 3]:
    result = read(f'index-acceptance-{number}-e2e-summary.json')
    assert datetime.datetime.fromisoformat(result['recordedAt']) > datetime.datetime.fromisoformat(mysql['recordedAt'])
    assert result['formalCase'] == f'TC-024-0{number}' and result['schemaVersion'] == '67'
    assert result['passed'] == 3 and result['failed'] == result['browserErrors'] == 0
    assert result['publicationRecordsChecked'] and result['isolatedInitialSnapshot']
    assert result['schema'] == 'zhixu_security_test' and not result['realModelCalls'] and not result['modelQualityEvaluated']
    assert result['documentChunks'] == 44 and result['adapter']['queryCalls'] > 0
    assert result['searchSourceSha256'] == digest(ROOT / 'backend/src/main/java/cn/zhixu/knowledge/search/FulltextSearchService.java')
    assert result['backendAdapterSha256'] == digest(ROOT / 'backend/src/main/java/cn/zhixu/knowledge/model/SiliconFlowEmbedding.java')
    assert len(set(result['indexGenerations'])) == (1 if number == 1 else 2)
    if number == 2:
        assert result['adapter']['failedCalls'] == 1
        assert result['adapter']['batchSizes'] == [32, 12, 32, 12, 12]
    log = (ROOT / f'.local/round86-case{number}-mysql.log').read_text(encoding='utf-8-sig', errors='replace')
    assert 'BUILD SUCCESS' in log and 'Tests run: 1, Failures: 0, Errors: 0, Skipped: 0' in log
    case_summaries.append(result['formalCase'])
restore = read('purge-ledger-restore-summary.json')
assert restore['checksPassed'] == 15
assert any('V67 publication records scrubbed' in item for item in restore['checks'])
assert datetime.datetime.fromisoformat(restore['recordedAt']) > datetime.datetime.fromisoformat(mysql['recordedAt'])
assert read('purge-ledger-e2e-summary.json')['passed'] == 2
ledger_log = (ROOT / '.local/round86-ledger-unit.log').read_text(encoding='utf-8-sig')
assert 'Ran 13 tests' in ledger_log and 'OK' in ledger_log
assert 'BUILD SUCCESS' in (ROOT / '.local/round86-package.log').read_text(encoding='utf-8-sig')
assert 'built in' in (ROOT / '.local/round86-frontend.log').read_text(encoding='utf-8-sig')
assert json.loads((ROOT / '.local/round86-ui-detector.json').read_text(encoding='utf-8-sig')) == []
jar = ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'
with zipfile.ZipFile(jar) as archive:
    assert not any('EmbeddingIndexAcceptanceTest' in name for name in archive.namelist())
    assert any(name.endswith('/db/migration/V67__embedding_publication_records.sql') for name in archive.namelist())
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
for case in case_summaries:
    row = next(row for row in tests if row['用例编号'] == case)
    assert row['执行状态'] == '通过（隔离模型契约夹具范围）' and '第八十六轮' in row['实际结果']
for item in read('../基线来源.json')['inputs']:
    assert digest(item['path']) == item['sha256']
config = load_config(ROOT / '.local/application.properties')
assert sql(config, 'SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1;') == [['67']]
assert sql(config, 'SELECT COUNT(*) FROM embedding_index_publication;') == [['0']]
assert read('embedding-publication-migration.json')['preservedGroups'] == 9
before = json.loads((ROOT / '.local/embedding-publication-migration-before.json').read_text(encoding='utf-8'))
# Reuse the migration check after the restore drill to catch late developer-data changes.
subprocess.check_call(['py', '-3.13', str(ROOT / 'tools/test-embedding-publication-migration.py'), '--stage', 'after'], cwd=ROOT)
health = {}
for name, url in [('frontend', 'http://127.0.0.1:5173'), ('backend', 'http://127.0.0.1:8080/actuator/health'),
                  ('processor', 'http://127.0.0.1:8088/health')]:
    headers = {'Authorization': 'Bearer ' + (ROOT / '.local/processor.token').read_text(encoding='utf-8').strip()} if name == 'processor' else {}
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=5) as response:
        assert response.status == 200
        health[name] = 200
worker = json.loads(subprocess.check_output(['py', '-3.13', str(ROOT / 'tools/purge-ledger-worker.py'), '--status'], cwd=ROOT, encoding='utf-8'))
assert worker['workerHealthy'] and worker['pending'] == 0
bindings = read('embedding-publication-bindings.json')
assert bindings['developmentLoopbackOnly'] and bindings['isolatedTestPortsClosed']
assert {row['LocalPort'] for row in bindings['listeners']} == {5173, 8080, 8088}
assert bindings['projectProcessesVerified'] == 4
assert read('database-checks.json')['migrationsApplied'] == 67
changed = ['frontend/src/components/EmbeddingIndex.tsx', 'frontend/src/components/EmbeddingPublications.tsx',
           'tools/purge_ledger.py', 'tools/purge-ledger-fixture.py', 'tools/purge-ledger-restore-drill.py',
           'tools/prepare_e2e.py', 'tools/embedding-index-acceptance-e2e.cjs']
output = {'recordedAt': datetime.datetime.now().astimezone().isoformat(), 'backendSourceSha256': backend,
          'backendJarSha256': digest(jar), 'sourceFingerprints': {name: digest(ROOT / name) for name in changed},
          'automatedRegression': {'h2': {'passed': 143, 'skipped': 1}, 'mysql': {'passed': 143, 'skipped': 1}},
          'newPublicationScenarios': 7, 'enhancedErasureScenario': True, 'ledgerUnitPassed': 13,
          'restoreChecksPassed': 15, 'originalCasesRechecked': case_summaries,
          'formalTestCounts': {'passed': 48, 'notExecuted': 342}, 'requirementCounts': counts,
          'frontendBuild': 'passed', 'backendPackage': 'passed', 'testFixtureExcludedFromJar': True,
          'migration': {'from': '66', 'to': '67', 'fingerprintGroupsPreserved': len(before), 'noPolicyBackfill': True},
          'health': health, 'ledgerWorker': worker, 'bindings': bindings, 'originalInputsUnchanged': True,
          'realModelCalls': False, 'modelQualityEvaluated': False, 'cloudUpdated': False,
          'limits': ['Metadata publication history only; no independent vector snapshot or rollback.',
                     'No per-library online chunk-policy publishing or model/dimension migration.',
                     'Record history retained until document erasure; configurable record retention remains pending.',
                     'Restore rehearsal uses isolated local database; no production capacity or cloud restore certification.']}
(ROOT / 'docs/evidence/embedding-publication-verification.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
print('Publication delivery verified: 143 passed per engine, 3 original cases, V67 preservation, 15 restore checks, healthy local runtime.')
