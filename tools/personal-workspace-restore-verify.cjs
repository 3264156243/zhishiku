const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..'), fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/personal-workspace-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const config = Object.fromEntries(fs.readFileSync(process.argv[2], 'utf8').split(/\r?\n/).filter(x => x.includes('=')).map(x => { const i = x.indexOf('='); return [x.slice(0, i), x.slice(i + 1)]; }));
assert.equal(new URL(config['spring.datasource.url'].replace(/^jdbc:/, '')).pathname, '/zhixu_security_test');
let client;
async function get(url) { const r = await client.get(url); assert.equal(r.status(), 200); return r.json(); }
async function main() {
  client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' });
  let csrf = await (await client.get('/api/auth/csrf')).json();
  assert.equal((await client.post('/api/auth/login', { form: { username: fixture.ownerName, password: fixture.ownerPassword }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  assert.deepEqual(await get('/api/search/history'), fixture.expectedHistory);
  assert.deepEqual(await get('/api/search/favorites'), fixture.expectedFavorites);
  const note = (await get('/api/notes/search?q=' + encodeURIComponent('正文值'))).find(x => x.id === fixture.note);
  assert.equal(note.content, fixture.markdown); assert.equal(note.version, fixture.noteVersion);
  const response = await client.get(`/api/notes/${fixture.note}/export?version=${fixture.noteVersion}`);
  assert.equal(response.status(), 200); assert.equal(await response.text(), '# 差旅笔记:导出\n\n' + fixture.markdown + '\n');
  assert.equal((await client.get(`/api/documents/${fixture.document}`)).status(), 404);
  console.log('Restored personal history/favorites/note search/export and source ACL verified.');
}
main().catch(e => { console.error(String(e.stack || e).replaceAll(fixture.ownerPassword, '[redacted]')); process.exitCode = 1; }).finally(async () => { if (client) await client.dispose(); });
