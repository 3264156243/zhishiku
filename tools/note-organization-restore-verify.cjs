const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..'), fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/note-organization-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const config = Object.fromEntries(fs.readFileSync(process.argv[2], 'utf8').split(/\r?\n/).filter(x => x.includes('=')).map(x => { const i = x.indexOf('='); return [x.slice(0, i), x.slice(i + 1)]; }));
assert.equal(new URL(config['spring.datasource.url'].replace(/^jdbc:/, '')).pathname, '/zhixu_security_test');
let client;
async function get(url) { const r = await client.get(url); assert.equal(r.status(), 200); return r.json(); }
async function main() {
  client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' });
  const csrf = await (await client.get('/api/auth/csrf')).json();
  assert.equal((await client.post('/api/auth/login', { form: { username: fixture.ownerName, password: fixture.ownerPassword }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  assert.deepEqual(await get('/api/note-groups'), fixture.groups);
  assert.deepEqual(await get(`/api/notes/${fixture.note}/organization`), fixture.filing);
  assert.deepEqual(await get(`/api/notes/${fixture.note}`), fixture.hidden);
  assert.deepEqual(await get(`/api/notes/${fixture.manual}`), fixture.manualNote);
  assert.deepEqual(await get('/api/notes/search?q=' + encodeURIComponent('派生秘密')), []);
  for (const suffix of ['origin', 'history', 'history/0', `export?version=${fixture.hidden.version}`]) assert.equal((await client.get(`/api/notes/${fixture.note}/${suffix}`)).status(), 404);
  assert.equal((await client.get(`/api/notes/${fixture.manual}/export?version=${fixture.manualNote.version}`)).status(), 200);
  console.log('Restored note filing, provenance gate, history/export restrictions and manual note verified after login.');
}
main().catch(e => { console.error(String(e.stack || e).replaceAll(fixture.ownerPassword, '[redacted]')); process.exitCode = 1; }).finally(async () => { if (client) await client.dispose(); });
