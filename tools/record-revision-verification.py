"""Verify round75 evidence and current-source fingerprints before publishing progress."""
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
    value = hashlib.sha256()
    for source in sorted((root / folder).rglob('*')):
        if source.is_file():
            value.update(str(source.relative_to(root)).encode())
            value.update(source.read_bytes())
    return value


def main():
    backend = fingerprint('backend/src')
    backend.update((root / 'backend/pom.xml').read_bytes())
    h2, mysql = [read(f'backend-{engine}.json') for engine in ('h2', 'mysql')]
    assert h2['backendSourceSha256'] == mysql['backendSourceSha256'] == backend.hexdigest()
    assert h2['passed'] == mysql['passed'] and h2['passed'] >= 165
    assert h2['failed'] == mysql['failed'] == 0
    assert {(t['class'], t['test']) for t in h2['tests']} == {(t['class'], t['test']) for t in mysql['tests']}
    cases = [read(f'revision-acceptance-{n}-e2e-summary.json') for n in (1, 2, 3)]
    for n, case in enumerate(cases, 1):
        assert case['formalCase'] == f'TC-027-0{n}' and case['isolatedInitialSnapshot']
        assert case['schema'] == 'zhixu_security_test' and case['failed'] == 0
    browser = read('revision-reader-e2e-summary.json')
    assert browser['passed'] == 11 and browser['failed'] == 0
    assert set(browser['supportedExtensions']) == {'txt', 'md', 'pdf', 'docx', 'xlsx', 'pptx', 'png', 'jpg', 'jpeg'}
    for entry in json.loads((root / 'docs/基线来源.json').read_text(encoding='utf-8'))['inputs']:
        assert hashlib.sha256(Path(entry['path']).read_bytes()).hexdigest() == entry['sha256']
    with (root / 'docs/需求追踪.csv').open(encoding='utf-8-sig', newline='') as f:
        requirements = list(csv.DictReader(f))
    with (root / 'docs/验收用例.csv').open(encoding='utf-8-sig', newline='') as f:
        acceptance = list(csv.DictReader(f))
    assert len(requirements) == 130 and len(acceptance) == 390
    assert sum(r['开发状态'] == '完整实现' for r in requirements) == 8
    assert sum(r['开发状态'].startswith('部分实现') for r in requirements) == 71
    assert sum(r['开发状态'] == '待开发' for r in requirements) == 51
    assert sum(r['执行状态'].startswith('通过') for r in acceptance) == 42
    assert sum(r['执行状态'] == '未执行' for r in acceptance) == 348
    assert (root / 'docs/需求追踪.csv').read_bytes().startswith(b'\xef\xbb\xbf')
    assert (root / 'docs/验收用例.csv').read_bytes().startswith(b'\xef\xbb\xbf')
    assert 'BUILD SUCCESS' in (root / '.local/round75-package.log').read_text(encoding='utf-8-sig', errors='replace')
    build = (root / '.local/frontend-build.log').read_text(encoding='utf-8-sig', errors='replace')
    assert 'built in' in build
    bundle = re.search(r'assets/index-[\w-]+\.js\s+([\d,.]+) kB', build)
    result = {
        'recordedAt': datetime.datetime.now().astimezone().isoformat(), 'round': 75,
        'backendSourceSha256': backend.hexdigest(), 'frontendSourceSha256': fingerprint('frontend/src').hexdigest(),
        'backendJarSha256': hashlib.sha256((root / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar').read_bytes()).hexdigest(),
        'regression': {'h2': h2['passed'], 'mysql': mysql['passed'], 'failed': 0, 'newBackendTests': 11,
                       'scope': 'SourcePreviewTest, SecurityWorkflowTest, ConversationCitationTest, DocumentEditLeaseTest, RetentionHoldTest, DownloadAdmissionTest',
                       'readerBrowserGroups': browser['passed'], 'originalCaseRuns': 3},
        'requirements': {'complete': 8, 'partial': 71, 'pending': 51},
        'formalAcceptance': {'passed': 42, 'notExecuted': 348, 'newlyPassed': 3, 'requirement': 'REQ-027'},
        'schema': 'V60 unchanged; no new persistent data structure',
        'build': {'backend': 'passed', 'frontend': 'passed', 'frontendMainBundleKB': float(bundle[1].replace(',', '')), 'bundleSizeWarning': True},
        'originalInputsSha256': 'unchanged',
        'models': 'mock-v1 for citation version mechanics only; no language/embedding API calls',
        'cloudDeployment': False,
        'limits': ['Historical conversation citations fail closed after source version changes; direct version reading remains available.',
                   'History reader permission/cleanup changes rechecked every5 seconds and on API requests; already seen content cannot be recalled.',
                   'Office uses existing safe conversion preview, not full native Office editing or pixel-perfect rendering.',
                   'Physical document purge and backup deletion ledger remain under REQ-030/122; production scale and quality acceptance unchanged.'],
    }
    (evidence / 'revision-verification.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Round75 fingerprints, original case evidence, source files and progress counts verified.')


if __name__ == '__main__':
    main()
