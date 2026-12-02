"""Summarize measured local runs without promoting them to production acceptance."""
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
evidence = ROOT / 'docs/evidence'
before = json.loads((evidence / 'search-load-baseline.json').read_text(encoding='utf-8'))
after = json.loads((evidence / 'search-load-after.json').read_text(encoding='utf-8'))
assert before['fixture'] == after['fixture'] and before['host'] == after['host']
assert before['passed'] == after['passed'] == 3 and before['failed'] == after['failed'] == 0
rows = []
for baseline, current in zip(before['scenarios'], after['scenarios'], strict=True):
    for name in ['concurrency', 'layout', 'requests', 'warmupRequestsExcluded']:
        assert baseline[name] == current[name]
    assert baseline['errors'] == current['errors'] == 0
    rows.append({'concurrency': baseline['concurrency'], 'layout': baseline['layout'],
                 'requestsPerRun': baseline['requests'], 'baselineP50Ms': baseline['p50Milliseconds'],
                 'afterP50Ms': current['p50Milliseconds'], 'baselineP95Ms': baseline['p95Milliseconds'],
                 'afterP95Ms': current['p95Milliseconds'],
                 'p95ChangePercent': round((current['p95Milliseconds'] / baseline['p95Milliseconds'] - 1) * 100, 1),
                 'baselineRequestsPerSecond': baseline['requestsPerSecond'],
                 'afterRequestsPerSecond': current['requestsPerSecond']})
def digest(path):
    value = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            value.update(block)
    return value.hexdigest()
output = {'date': '2026-11-14', 'scope': 'sequential local synthetic development baseline comparison',
          'fixture': before['fixture'], 'host': before['host'], 'scenarios': rows,
          'baselineBinarySha256': digest(ROOT / '.local/round9-baseline.jar'),
          'afterBinarySha256': digest(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
          'measuredRequestsPerRun': sum(item['requests'] for item in before['scenarios']),
          'limitations': ['same retained disposable fixture; direct SQL seeding bypasses business imports',
                         '24 measured requests per scenario after three warmups; no statistical SLA conclusion',
                         'single JVM and local MySQL; existing library row locks still serialize same-library reads',
                         'formal acceptance needs 100000 documents, 1000000 chunks, 100 concurrent users and 20 minutes steady state; not executed']}
(evidence / 'search-load-comparison.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
for row in rows:
    print(f"{row['layout']}, concurrency {row['concurrency']}: p95 {row['baselineP95Ms']} -> {row['afterP95Ms']} ms; requests/s {row['baselineRequestsPerSecond']} -> {row['afterRequestsPerSecond']}")
