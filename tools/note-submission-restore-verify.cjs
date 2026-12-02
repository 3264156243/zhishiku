const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/note-submission-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const config = Object.fromEntries(fs.readFileSync(process.argv[2], 'utf8').split(/\r?\n/).filter(line => line.includes('=')).map(line => {
  const position = line.indexOf('=');
  return [line.slice(0, position), line.slice(position + 1)];
}));
assert.equal(new URL(config['spring.datasource.url'].replace(/^jdbc:/, '')).pathname, '/zhixu_security_test');
let client;
async function get(url) {
  const result = await client.get(url);
  assert.equal(result.status(), 200);
  return result.json();
}
async function main() {
  client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' });
  let csrf = await (await client.get('/api/auth/csrf')).json();
  assert.equal((await client.post('/api/auth/login', { form: { username: fixture.ownerName, password: fixture.ownerPassword }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  csrf = await get('/api/auth/csrf');
  assert.deepEqual(await get(`/api/documents/${fixture.manualDocument}`), fixture.manualSnapshot);
  const manualOrigin = await get(`/api/documents/${fixture.manualDocument}/note-origin`);
  assert.equal(manualOrigin.sourceBound, false);
  const submissions = await get(`/api/notes/${fixture.manualNote}/submissions`);
  assert.equal(submissions.length, 1);
  assert.equal(submissions[0].documentId, fixture.manualDocument);
  for (const suffix of ['', '/versions', '/note-origin'])
    assert.equal((await client.get(`/api/documents/${fixture.derivedDocument}${suffix}`)).status(), 404);
  const headers = { [csrf.headerName]: csrf.token };
  assert.equal((await client.post(`/api/documents/${fixture.derivedDocument}/download`, { headers })).status(), 404);
  assert.equal((await client.post(`/api/documents/${fixture.manualDocument}/download`, { headers })).status(), 200);
  assert.equal((await get(`/api/search/fulltext?q=${encodeURIComponent('派生入库秘密')}&mode=exact&libraryId=${fixture.target}`)).total, 0);
  console.log('Restored submission snapshots, source-bound access restrictions and manual download verified after login.');
}
main().catch(error => { console.error(String(error.stack || error).replaceAll(fixture.ownerPassword, '[redacted]')); process.exitCode = 1; }).finally(async () => { if (client) await client.dispose(); });
