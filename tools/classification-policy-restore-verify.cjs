const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..'), fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/classification-history-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const config = Object.fromEntries(fs.readFileSync(process.argv[2], 'utf8').split(/\r?\n/).filter(x => x.includes('=')).map(x => { const i = x.indexOf('='); return [x.slice(0, i), x.slice(i + 1)]; }));
assert.equal(new URL(config['spring.datasource.url'].replace(/^jdbc:/, '')).pathname, '/zhixu_security_test');
const clients = [];
async function login(username, password) { const c = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(c); const csrf = await (await c.get('/api/auth/csrf')).json(); assert.equal((await c.post('/api/auth/login', { form: { username, password }, headers: { [csrf.headerName]: csrf.token } })).status(), 200); return c; }
async function get(c, url) { const r = await c.get(url); assert.equal(r.status(), 200); return r.json(); }
async function main() {
  const owner = await login(fixture.ownerName, fixture.ownerPassword), editor = await login(fixture.editorName, fixture.password);
  const historyUrl = `/api/documents/${fixture.document}/metadata/history`, policyUrl = `/api/libraries/${fixture.library}/reminder-policy`;
  assert.deepEqual(await get(owner, historyUrl + '?size=50'), fixture.expectedHistory);
  assert.deepEqual(await get(owner, policyUrl), fixture.expectedPolicy);
  assert.deepEqual((await get(owner, '/api/governance-todos?state=all')).items, fixture.expectedTodos);
  assert.equal((await editor.get(historyUrl)).status(), 403); assert.equal((await editor.get(policyUrl)).status(), 403);
  assert.equal((await get(owner, `/api/documents/${fixture.document}`)).sha256, fixture.contentSha256);
  console.log('Restored classification history, policy version, acknowledgements and authorization verified through login APIs.');
}
main().catch(e => { console.error(String(e.stack || e).replaceAll(fixture.password, '[redacted]').replaceAll(fixture.ownerPassword, '[redacted]')); process.exitCode = 1; }).finally(async () => { for (const c of clients) await c.dispose(); });
