const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..'), fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/metadata-history-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const configPath = process.argv[2] || process.env.HISTORY_RESTORE_CONFIG;
assert.ok(configPath, 'A restored private configuration path is required');
const config = Object.fromEntries(fs.readFileSync(configPath, 'utf8').split(/\r?\n/).filter(line => line.includes('=')).map(line => { const n = line.indexOf('='); return [line.slice(0, n), line.slice(n + 1)]; }));
const address = new URL(config['spring.datasource.url'].replace(/^jdbc:/, '')); assert.equal(address.hostname, '127.0.0.1'); assert.equal(address.port, '3306'); assert.equal(address.pathname, '/zhixu_security_test');
const clients = [];
async function login(username, password) { const client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(client); const csrf = await (await client.get('/api/auth/csrf')).json(); assert.equal((await client.post('/api/auth/login', { form: { username, password }, headers: { [csrf.headerName]: csrf.token } })).status(), 200); return client; }
async function get(client, url) { const response = await client.get(url); assert.equal(response.status(), 200); return response.json(); }
async function main() {
  const owner = await login(fixture.ownerName, fixture.ownerPassword), editor = await login(fixture.editorName, fixture.password), reader = await login(fixture.readerName, fixture.password);
  const url = `/api/documents/${fixture.document}/metadata/history`;
  const history = await get(owner, url + '?size=50'); assert.deepEqual(history, fixture.expectedHistory);
  const first = await get(owner, url + '?page=0&size=2'), second = await get(owner, url + '?page=1&size=2'); assert.equal(first.total, fixture.expectedHistory.total); assert.equal(first.items.length, 2); assert.ok(first.items.every(item => !second.items.some(other => item.id === other.id)));
  assert.equal((await editor.get(url)).status(), 403); assert.equal((await reader.get(url)).status(), 403);
  assert.equal((await get(owner, `/api/documents/${fixture.document}/metadata`)).canViewHistory, true); assert.equal((await get(reader, `/api/documents/${fixture.document}/metadata`)).canViewHistory, false);
  assert.ok(history.items.some(item => item.after.replacementRestricted));
  for (const item of history.items) for (const snapshot of [item.before, item.after].filter(Boolean)) if (snapshot.replacementRestricted) { assert.equal(snapshot.replacementDocumentId, null); assert.equal(snapshot.replacementTitle, null); }
  assert.equal((await owner.get(`/api/documents/${fixture.target}`)).status(), 404);
  const document = await get(owner, `/api/documents/${fixture.document}`); assert.equal(document.sha256, fixture.contentSha256); assert.equal(document.title, fixture.currentTitle);
  console.log('Restored history snapshots, pagination, owner/reader permissions, restricted targets and original hash verified.');
}
main().catch(error => { console.error(String(error.stack || error.message).replaceAll(fixture.password, '[redacted]').replaceAll(fixture.ownerPassword, '[redacted]')); process.exitCode = 1; }).finally(async () => { for (const client of clients) await client.dispose(); });
