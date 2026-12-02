"""Collect current-source evidence for the recycling/restore slice, separate from formal acceptance."""
import csv
import datetime
import hashlib
import json
import re
from pathlib import Path

root = Path(__file__).resolve().parents[1]
evidence = root / 'docs/evidence'


def read(name):
    return json.loads((evidence / name).read_text(encoding='utf-8-sig'))


def fingerprint(folder):
    result = hashlib.sha256()
    for item in sorted((root / folder).rglob('*')):
        if item.is_file():
            result.update(str(item.relative_to(root)).encode())
            result.update(item.read_bytes())
    return result


def main():
    backend = fingerprint('backend/src')
    backend.update((root / 'backend/pom.xml').read_bytes())
    h2, mysql = [read(f'backend-{engine}.json') for engine in ('h2', 'mysql')]
    assert h2['backendSourceSha256'] == mysql['backendSourceSha256'] == backend.hexdigest()
    assert h2['passed'] == mysql['passed'] == 156 and h2['failed'] == mysql['failed'] == 0
    assert {(t['class'], t['test']) for t in h2['tests']} == {(t['class'], t['test']) for t in mysql['tests']}
    browser = read('recycle-lifecycle-e2e-summary.json')
    assert browser['passed'] == 4 and browser['failed'] == browser['browserErrors'] == 0
    assert browser['schema'] == 'zhixu_security_test' and browser['formalAcceptance'] is False
    assert browser['permanentDeletionEnabled'] is False
    for item in json.loads((root / 'docs/基线来源.json').read_text(encoding='utf-8'))['inputs']:
        assert hashlib.sha256(Path(item['path']).read_bytes()).hexdigest() == item['sha256']
    with (root / 'docs/需求追踪.csv').open(encoding='utf-8-sig', newline='') as f:
        requirements = list(csv.DictReader(f))
    with (root / 'docs/验收用例.csv').open(encoding='utf-8-sig', newline='') as f:
        cases = list(csv.DictReader(f))
    assert len(requirements) == 130 and len(cases) == 390
    assert sum(r['开发状态'] == '完整实现' for r in requirements) == 8
    assert sum(r['开发状态'].startswith('部分实现') for r in requirements) == 71
    assert sum(r['开发状态'] == '待开发' for r in requirements) == 51
    assert sum(r['执行状态'].startswith('通过') for r in cases) == 42
    assert sum(r['执行状态'] == '未执行' for r in cases) == 348
    assert (root / 'docs/需求追踪.csv').read_bytes().startswith(b'\xef\xbb\xbf')
    build = (root / '.local/round76-frontend-build.log').read_text(encoding='utf-8-sig', errors='replace')
    assert 'built in' in build
    assert 'BUILD SUCCESS' in (root / '.local/round76-package.log').read_text(encoding='utf-8-sig', errors='replace')
    size = float(re.search(r'assets/index-[\w-]+\.js\s+([\d,.]+) kB', build)[1].replace(',', ''))
    result = {
        'round': 76, 'recordedAt': datetime.datetime.now().astimezone().isoformat(),
        'backendSourceSha256': backend.hexdigest(), 'frontendSourceSha256': fingerprint('frontend/src').hexdigest(),
        'backendJarSha256': hashlib.sha256((root / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar').read_bytes()).hexdigest(),
        'regression': {'h2': 156, 'mysql': 156, 'newBackendTests': 14, 'browserGroups': 4, 'failed': 0,
                       'scope': 'RecycleLifecycleTest, SecurityWorkflowTest, RetentionHoldTest, NoteSubmissionTest, FulltextSearchTest'},
        'requirements': {'complete': 8, 'partial': 71, 'pending': 51},
        'formalAcceptance': {'passed': 42, 'notExecuted': 348, 'newlyPassed': 0},
        'confirmedDeletionPolicy': 'After30 days; manual by manager with current content read rights; retention hold forbids deletion.',
        'permanentDeletionImplemented': False,
        'build': {'backend': 'passed', 'frontend': 'passed', 'frontendMainBundleKB': size, 'bundleSizeWarning': True},
        'schema': 'V60 unchanged', 'originalInputsSha256': 'unchanged',
        'externalModelCalls': False, 'cloudDeployment': False,
        'limits': ['Permanent purge, physical object reclamation and deletion ledger remain the next implementation slice.',
                   'Retained vector records remain inaccessible while recycled; no model re-embedding performed.',
                   'Current strict provenance snapshots remain effective after restoration; restoring a source does not silently reauthorize derived content.',
                   'Review/list use the existing latest100 recycled documents; complete pagination remains pending.',
                   'No new schema or original-content persistence change; prior backup restoration scenarios were not rerun.'],
    }
    (evidence / 'recycle-lifecycle-verification.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Round76: fingerprints,156/156 backend checks,4 browser groups and unchanged formal totals verified.')


if __name__ == '__main__':
    main()
