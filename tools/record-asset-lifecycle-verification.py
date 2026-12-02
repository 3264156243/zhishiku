"""Collect round71 evidence without reading or exporting credentials."""
import csv
import datetime
import hashlib
import json
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
EVIDENCE = ROOT / 'docs/evidence'


def read(name):
    return json.loads((EVIDENCE / name).read_text(encoding='utf-8-sig'))


def fingerprint(paths):
    digest = hashlib.sha256()
    for path in sorted(paths):
        if path.is_file():
            digest.update(str(path.relative_to(ROOT)).encode())
            digest.update(path.read_bytes())
    return digest.hexdigest()


def main():
    h2, mysql = (read('backend-' + engine + '.json') for engine in ('h2', 'mysql'))
    digest = hashlib.sha256()
    for source in sorted((ROOT / 'backend/src').rglob('*')):
        if source.is_file():
            digest.update(str(source.relative_to(ROOT)).encode())
            digest.update(source.read_bytes())
    digest.update((ROOT / 'backend/pom.xml').read_bytes())
    backend_sha = digest.hexdigest()
    assert h2['backendSourceSha256'] == mysql['backendSourceSha256'] == backend_sha
    assert h2['passed'] == mysql['passed'] == 143
    assert h2['failed'] == mysql['failed'] == 0
    assert {(r['class'], r['test']) for r in h2['tests']} == {(r['class'], r['test']) for r in mysql['tests']}
    browser = [read(name + '-e2e-summary.json') for name in ('asset-lifecycle', 'asset-import')]
    assert [item['passed'] for item in browser] == [6, 5]
    assert all(item['failed'] == item['browserErrors'] == 0 for item in browser)
    assert 'BUILD SUCCESS' in (ROOT / '.local/round71-package.log').read_text(encoding='utf-8-sig', errors='replace')
    assert 'built in' in (ROOT / '.local/round71-frontend-build.log').read_text(encoding='utf-8-sig', errors='replace')
    inputs = json.loads((ROOT / 'docs/基线来源.json').read_text(encoding='utf-8'))['inputs']
    for item in inputs:
        assert hashlib.sha256(Path(item['path']).read_bytes()).hexdigest() == item['sha256']
    tracking = ROOT / 'docs/需求追踪.csv'
    assert tracking.read_bytes().startswith(b'\xef\xbb\xbf')
    with tracking.open(encoding='utf-8-sig', newline='') as stream:
        requirements = list(csv.DictReader(stream))
    with (ROOT / 'docs/验收用例.csv').open(encoding='utf-8-sig', newline='') as stream:
        cases = list(csv.DictReader(stream))
    assert len(requirements) == 130 and len(cases) == 390
    statuses = Counter(row['执行状态'] for row in cases)
    complete = sum(row['开发状态'] == '完整实现' for row in requirements)
    partial = sum(row['开发状态'].startswith('部分实现') for row in requirements)
    pending = sum(row['开发状态'] == '待开发' for row in requirements)
    assert (complete, partial, pending) == (6, 73, 51)
    assert sum(count for state, count in statuses.items() if state.startswith('通过')) == 36
    assert statuses['未执行'] == 354
    output = {
        'recordedAt': datetime.datetime.now().astimezone().isoformat(),
        'round': 71,
        'backendSourceSha256': backend_sha,
        'frontendSourceSha256': fingerprint(list((ROOT / 'frontend/src').rglob('*')) + [ROOT / 'frontend/package.json', ROOT / 'frontend/package-lock.json']),
        'backendJarSha256': hashlib.sha256((ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar').read_bytes()).hexdigest(),
        'automatedRegression': {'h2': 143, 'mysql': 143, 'newTaskBatchTests': 13, 'failed': 0},
        'browserRegression': {'passedGroups': 11, 'failed': 0, 'summaries': ['asset-lifecycle-e2e-summary.json', 'asset-import-e2e-summary.json']},
        'build': {'backend': 'passed', 'frontend': 'passed', 'frontendMainBundleKB': 1689.67, 'bundleSizeWarning': True},
        'originalRequirementInputsSha256': 'unchanged',
        'requirementStatus': {'complete': complete, 'partial': partial, 'pending': pending},
        'formalAcceptance': {'passed': 36, 'notExecuted': 354, 'newlyPassedInThisRound': 0},
        'databaseMigration': 'No new migration; development schema remains V57',
        'models': 'No new model calls or configuration changes',
        'limitations': ['Task directory limited to latest100 visible records', 'Cross-page background upload not implemented', 'Per-page damaged-document reports and parsing completion notifications pending', 'No cloud deployment this round'],
    }
    (EVIDENCE / 'asset-lifecycle-verification.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Round71: H2=143, MySQL=143, browser=11; source fingerprints, original inputs and formal counts verified.')


if __name__ == '__main__':
    main()
