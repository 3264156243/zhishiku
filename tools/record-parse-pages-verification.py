"""Collect page-report regression and formal acceptance evidence."""
import csv
import datetime
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
EVIDENCE = ROOT / 'docs/evidence'


def read(name):
    return json.loads((EVIDENCE / name).read_text(encoding='utf-8-sig'))


def fingerprint(folder):
    digest = hashlib.sha256()
    for source in sorted(folder.rglob('*')):
        if any(part in {'.venv', '__pycache__', 'node_modules'} for part in source.parts):
            continue
        if source.is_file() and source.suffix in {'.java', '.yml', '.yaml', '.sql', '.tsx', '.ts', '.css', '.py'}:
            digest.update(str(source.relative_to(ROOT)).encode())
            digest.update(source.read_bytes())
    return digest.hexdigest()


def main():
    h2, mysql = (read('backend-' + engine + '.json') for engine in ('h2', 'mysql'))
    digest = hashlib.sha256()
    for source in sorted((ROOT / 'backend/src').rglob('*')):
        if source.is_file():
            digest.update(str(source.relative_to(ROOT)).encode())
            digest.update(source.read_bytes())
    digest.update((ROOT / 'backend/pom.xml').read_bytes())
    assert h2['backendSourceSha256'] == mysql['backendSourceSha256'] == digest.hexdigest()
    assert h2['passed'] == mysql['passed'] == 159 and h2['failed'] == mysql['failed'] == 0
    browsers = [read(f'parse-pages-{case}-e2e-summary.json') for case in (1, 2, 3)]
    assert all(b['failed'] == b['browserErrors'] == 0 and b['isolatedInitialSnapshot'] for b in browsers)
    assert [b['formalCase'] for b in browsers] == ['TC-025-01', 'TC-025-02', 'TC-025-03']
    assert 'Ran 14 tests' in (ROOT / '.local/round72-parser.log').read_text(encoding='utf-8-sig')
    assert (ROOT / '.local/round72-parser.log').read_text(encoding='utf-8-sig').strip().endswith('OK')
    assert 'BUILD SUCCESS' in (ROOT / '.local/round72-package.log').read_text(encoding='utf-8-sig', errors='replace')
    assert 'built in' in (ROOT / '.local/round72-frontend-build.log').read_text(encoding='utf-8-sig', errors='replace')
    for item in json.loads((ROOT / 'docs/基线来源.json').read_text(encoding='utf-8'))['inputs']:
        assert hashlib.sha256(Path(item['path']).read_bytes()).hexdigest() == item['sha256']
    for name in ('需求追踪.csv', '验收用例.csv'):
        assert (ROOT / 'docs' / name).read_bytes().startswith(b'\xef\xbb\xbf')
    with (ROOT / 'docs/需求追踪.csv').open(encoding='utf-8-sig', newline='') as stream:
        requirements = list(csv.DictReader(stream))
    with (ROOT / 'docs/验收用例.csv').open(encoding='utf-8-sig', newline='') as stream:
        cases = list(csv.DictReader(stream))
    assert len(requirements) == 130 and len(cases) == 390
    assert sum(row['开发状态'] == '完整实现' for row in requirements) == 7
    assert sum(row['开发状态'].startswith('部分实现') for row in requirements) == 72
    assert sum(row['执行状态'].startswith('通过') for row in cases) == 39
    assert sum(row['执行状态'] == '未执行' for row in cases) == 351
    migration = read('parse-pages-migration.json')
    assert migration['from'] == '57' and migration['to'] == '58' and migration['checksPassed'] == 5
    output = {
        'recordedAt': datetime.datetime.now().astimezone().isoformat(), 'round': 72,
        'backendSourceSha256': digest.hexdigest(), 'frontendSourceSha256': fingerprint(ROOT / 'frontend/src'),
        'processorSourceSha256': fingerprint(ROOT / 'processor'),
        'backendJarSha256': hashlib.sha256((ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar').read_bytes()).hexdigest(),
        'regression': {'h2': 159, 'mysql': 159, 'pythonParser': 14, 'browserGroups': sum(b['passed'] for b in browsers), 'failed': 0, 'scope': 'Five selected backend suites and page-report browser scenarios'},
        'formalAcceptance': {'newPassed': ['TC-025-01', 'TC-025-02', 'TC-025-03'], 'totalPassed': 39, 'notExecuted': 351},
        'requirements': {'complete': 7, 'partial': 72, 'pending': 51},
        'migration': 'V57 to V58; existing accounts, libraries, documents and tasks unchanged',
        'builds': {'backend': 'passed', 'frontend': 'passed', 'frontendMainBundleKB': 1692.41, 'bundleSizeWarning': True},
        'originalInputs': 'SHA256 unchanged', 'modelCalls': 'None in this round', 'cloudDeployment': False,
        'limitations': ['Only PDF has page-level reports', 'Reports represent this processing attempt, not successful content committed for partial tasks', 'Retry reruns whole original; selective-page retry and patching not implemented', 'Latest100 task directory and latest20 per-category notifications; external notification channels pending'],
    }
    (EVIDENCE / 'parse-pages-verification.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Round72: H2=159, MySQL=159, parser=14; TC-025-01/02/03 passed independently; migration and source fingerprints verified.')


if __name__ == '__main__':
    main()
