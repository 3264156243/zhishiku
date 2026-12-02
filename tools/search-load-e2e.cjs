const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict'), os = require('os');
const root = path.resolve(__dirname, '..');
const config = Object.fromEntries(fs.readFileSync(path.join(root, '.local/e2e.properties'), 'utf8').split(/\r?\n/).filter(line => line.includes('=')).map(line => { const n = line.indexOf('='); return [line.slice(0, n), line.slice(n + 1)]; }));
const address = new URL(config['spring.datasource.url'].replace(/^jdbc:/, ''));
assert.equal(address.hostname, '127.0.0.1'); assert.equal(address.pathname, '/zhixu_security_test');
const fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/search-load-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const label = process.env.SEARCH_LOAD_LABEL || 'current'; assert.match(label, /^[a-z0-9-]{1,32}$/);
const perScenario = Number(process.env.SEARCH_LOAD_REQUESTS || 24); assert.ok(Number.isInteger(perScenario) && perScenario >= 8 && perScenario <= 200);
const clients = [], checks = [], scenarios = [];
const secret = config['knowledge.bootstrap.password'];
const passed = name => checks.push({ name, result: 'passed' });
async function login(username) {
  const context = await request.newContext({ baseURL: 'http://127.0.0.1:8081', timeout: 120000 }); clients.push(context);
  const csrf = await (await context.get('/api/auth/csrf')).json();
  assert.equal((await context.post('/api/auth/login', { form: { username, password: secret }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  return context;
}
function url(scope, keyword, mode = 'fulltext', inactive = false) {
  return '/api/search/fulltext?' + new URLSearchParams({ q: keyword, libraryId: fixture.libraries[scope], page: 1, pageSize: 50, mode, includeInactive: inactive });
}
const percentile = (values, fraction) => values.slice().sort((a, b) => a - b)[Math.max(0, Math.ceil(values.length * fraction) - 1)];
async function main() {
  const reader = await login('qa_load_reader'), outsider = await login('qa_load_outsider');
  const hidden = new Set(fixture.hiddenIds);
  for (const scope of ['Synthetic search A', 'Synthetic search B']) for (const keyword of ['差旅报销', '研发流程']) {
    const response = await reader.get(url(scope, keyword)); assert.equal(response.status(), 200); const data = await response.json();
    assert.equal(data.total, fixture.expected[scope][keyword] || 0); assert.equal(data.items.length, Math.min(50, data.total));
    assert.ok(data.items.every(item => !hidden.has(item.id) && item.libraryId === fixture.libraries[scope] && item.validityState === 'ACTIVE'));
    const inactive = await (await reader.get(url(scope, keyword, 'exact', true))).json();
    assert.equal(inactive.total, fixture.expected[scope][keyword + ':includeInactive'] || 0);
  }
  passed('synthetic default and includeInactive totals match independently calculated ACL/status/date/replacement scope');
  assert.equal((await outsider.get(url('Synthetic search A', '差旅报销'))).status(), 404);
  const none = await (await outsider.get('/api/search/fulltext?q=' + encodeURIComponent('差旅报销'))).json(); assert.equal(none.total, 0);
  passed('unassigned outsider receives no authorized scope or titles');
  for (const concurrency of [1, 4, 8]) for (const layout of ['shared-library', 'two-library-spread']) {
    // Warm up application/JIT/connection/index caches; these timings are excluded.
    for (let warmup = 0; warmup < 3; warmup++) assert.equal((await reader.get(url('Synthetic search A', '差旅报销'))).status(), 200);
    let next = 0, errors = 0; const durations = []; const started = performance.now();
    await Promise.all(Array.from({ length: concurrency }, async () => {
      for (;;) {
        const index = next++; if (index >= perScenario) break;
        const scope = layout === 'two-library-spread' && index % 2 ? 'Synthetic search B' : 'Synthetic search A';
        const keyword = index % 2 ? '差旅报销' : '研发流程'; const before = performance.now();
        try {
          const response = await reader.get(url(scope, keyword)); assert.equal(response.status(), 200);
          const data = await response.json(); assert.equal(data.total, fixture.expected[scope][keyword] || 0);
          assert.ok(data.items.every(item => !hidden.has(item.id) && item.libraryId === fixture.libraries[scope]));
        } catch (failure) { errors++; }
        durations.push(performance.now() - before);
      }
    }));
    const elapsed = performance.now() - started;
    scenarios.push({ concurrency, layout, requests: perScenario, errors, elapsedMilliseconds: Math.round(elapsed), requestsPerSecond: Number((perScenario * 1000 / elapsed).toFixed(2)), p50Milliseconds: Math.round(percentile(durations, .5)), p95Milliseconds: Math.round(percentile(durations, .95)), maximumMilliseconds: Math.round(Math.max(...durations)), warmupRequestsExcluded: 3 });
    assert.equal(errors, 0, 'load responses must preserve authorized totals and complete without errors');
  }
  passed('shared-library and two-library load scenarios preserve response authorization at concurrency 1, 4 and 8');
  const result = { date: '2026-11-14', label, scope: 'local warmed synthetic API measurement; not production capacity acceptance', fixture: { documents: fixture.documents, indexChunks: fixture.indexChunks, shape: fixture.shape, fixtureMethod: fixture.fixtureMethod }, host: { node: process.version, logicalCpus: os.cpus().length, totalMemoryBytes: os.totalmem() }, passed: checks.length, failed: 0, checks, scenarios, limitations: ['single JVM and local MySQL; no production SLA threshold', 'read authorization keeps library locks; same-library reads queue', 'two-library spread is a separate layout, not a replacement for shared-library results', 'no model APIs, production-scale original file sizes, cold-cache or external network latency'] };
  fs.writeFileSync(path.join(root, `docs/evidence/search-load-${label}.json`), JSON.stringify(result, null, 2));
  console.log(`${label}: ${checks.length} load correctness checks passed, ${scenarios.length} measured scenarios.`);
}
main().catch(error => { console.error(String(error.stack || error.message).replaceAll(secret, '[redacted]')); process.exitCode = 1; }).finally(async () => { for (const client of clients) await client.dispose(); });
