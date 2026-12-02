"""Check current batch-index evidence, preserved scope and local runtime; never print secrets."""
import csv
import datetime
import hashlib
import io
import json
import subprocess
import urllib.request
from pathlib import Path
from project_data import ROOT, load_config, sql

evidence = ROOT / 'docs/evidence'
def read(name):
    return json.loads((evidence / name).read_text(encoding='utf-8-sig'))
def digest(path):
    return hashlib.sha256((ROOT / path).read_bytes()).hexdigest()

fingerprint = hashlib.sha256()
for path in sorted((ROOT / 'backend/src').rglob('*')):
    if path.is_file():
        fingerprint.update(str(path.relative_to(ROOT)).encode())
        fingerprint.update(path.read_bytes())
fingerprint.update((ROOT / 'backend/pom.xml').read_bytes())
backend = fingerprint.hexdigest()
for engine in ['h2', 'mysql']:
    result = read(f'embedding-batch-{engine}.json')
    assert result['passed'] == 102 and result['failed'] == 0 and result['skipped'] == 1
    assert result['backendSourceSha256'] == backend and not result['realModelCalls']
web = read('embedding-batch-e2e-summary.json')
assert web['passed'] == 5 and web['failed'] == 0 and web['browserErrors'] == 0
assert not web['realModelCalls'] and web['runnerDisabled'] and web['syntheticCheckpointForRenderingOnly']
assert not web['formalAcceptance']
assert web['backendJarSha256'] == digest('backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar')
assert web['frontendComponentSha256'] == digest('frontend/src/components/EmbeddingIndex.tsx')
assert web['taskPageSha256'] == digest('frontend/src/pages/Tasks.tsx')
migration = read('embedding-batch-migration.json')
assert migration['checksPassed'] == 9 and migration['from'] == '65' and migration['to'] == '66'
assert migration['automaticUpdatePolicies'] == migration['queuedJobs'] == migration['stagedVectors'] == 0
for item in read('../基线来源.json')['inputs']:
    assert hashlib.sha256(Path(item['path']).read_bytes()).hexdigest() == item['sha256']

tables = {}
for name in ['需求追踪.csv', '验收用例.csv']:
    raw = (ROOT / 'docs' / name).read_bytes()
    assert raw.startswith(b'\xef\xbb\xbf')
    tables[name] = list(csv.DictReader(io.StringIO(raw.decode('utf-8-sig'))))
rows, cases = tables['需求追踪.csv'], tables['验收用例.csv']
counts = {'complete': sum(r['开发状态'] == '完整实现' for r in rows),
          'partial': sum(r['开发状态'].startswith('部分') for r in rows),
          'pending': sum(r['开发状态'] == '待开发' for r in rows)}
assert len(rows) == 130 and counts == {'complete': 9, 'partial': 70, 'pending': 51}
assert len(cases) == 390 and sum(r['执行状态'].startswith('通过') for r in cases) == 45
assert all(r['系统验收状态'] == '未执行' and '第八十二轮' in r['开发状态']
           for r in rows if r['需求编号'] in {'REQ-024', 'REQ-089', 'REQ-123'})
config = load_config(ROOT / '.local/application.properties')
assert sql(config, 'SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1;') == [['66']]
for table in ['embedding_job', 'embedding_job_stage', 'embedding_update_policy']:
    assert sql(config, f'SELECT COUNT(*) FROM {table};') == [['0']]
health = {}
for name, url in [('frontend', 'http://127.0.0.1:5173'),
                  ('backend', 'http://127.0.0.1:8080/actuator/health'),
                  ('processor', 'http://127.0.0.1:8088/health')]:
    headers = {'Authorization': 'Bearer ' + (ROOT / '.local/processor.token').read_text(encoding='utf-8').strip()} if name == 'processor' else {}
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=5) as response:
        assert response.status == 200
        health[name] = {'url': url, 'status': 200}
bindings = read('embedding-batch-bindings.json')
assert bindings['developmentLoopbackOnly'] and bindings['isolatedTestPortsClosed']
assert {item['LocalPort'] for item in bindings['listeners']} == {5173, 8080, 8088}
worker = json.loads(subprocess.check_output(['py', '-3.13', str(ROOT / 'tools/purge-ledger-worker.py'), '--status'], cwd=ROOT, encoding='utf-8'))
assert worker['workerHealthy'] and worker['pending'] == 0
ledger_log = (ROOT / '.local/round82-ledger.log').read_text(encoding='utf-8-sig')
assert 'Ran 13 tests' in ledger_log and 'OK' in ledger_log
assert 'BUILD SUCCESS' in (ROOT / '.local/round82-package.log').read_text(encoding='utf-8-sig')
assert 'built in' in (ROOT / '.local/round82-frontend.log').read_text(encoding='utf-8-sig')
files = {}
for folder in ['backend/src', 'frontend/src', 'tools']:
    for path in sorted((ROOT / folder).rglob('*')):
        if path.is_file() and path.suffix in {'.java', '.sql', '.ts', '.tsx', '.css', '.py', '.ps1', '.cjs'}:
            files[path.relative_to(ROOT).as_posix()] = digest(path)
output = {
    'recordedAt': datetime.datetime.now().astimezone().isoformat(),
    'backendSourceSha256': backend,
    'automatedRegression': {'h2': {'passed': 102, 'skipped': 1}, 'mysql': {'passed': 102, 'skipped': 1},
                            'scope': '4 selected classes including inherited tests; 13 new batch scenarios'},
    'browserChecks': 5, 'syntheticCheckpointForRenderingOnly': True, 'ledgerTrustChecks': 13,
    'migrationChecks': 9, 'requirementCounts': counts, 'formalTestCounts': {'passed': 45, 'notExecuted': 345},
    'developmentSchema': '66', 'automaticPolicies': 0, 'developmentIndexJobs': 0, 'developmentStagedVectors': 0,
    'health': health, 'bindings': bindings, 'ledgerWorker': worker, 'originalInputsUnchanged': True,
    'realModelCalls': False, 'cloudUpdated': False, 'sourceFingerprints': files,
    'limits': ['Controlled pilot: 512 passages/document, 32/request, 1024/library, at most 4 approved libraries.',
               'Configurable semantic splitting, model migration and independent index snapshots remain pending.',
               'Latest job per document; complete task history, unified priorities and distributed capacity remain pending.',
               'Failed-stage retention governance remains pending; manual retry starts a new generation.',
               'No real-model quality test or additional original acceptance case executed.',
               'Full backup/restore drill was not repeated; ledger trust and online erasure integration checked.']}
(evidence / 'embedding-batch-verification.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
print('Round 82 verified: preserved inputs and counts; batch evidence matches source; local runtime healthy.')
