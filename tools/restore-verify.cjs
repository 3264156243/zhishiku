const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict'), crypto = require('crypto');
const root = path.resolve(__dirname, '..');
const retentionMode = process.argv.includes('--retention');
const fixture = JSON.parse(fs.readFileSync(path.join(root, retentionMode ? '.local/version-governance-fixture.json' : '.local/restore-fixture.json'), 'utf8'));
const hash = value => crypto.createHash('sha256').update(value).digest('hex');
const clients = [];
async function login(username) {
  const client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(client);
  let csrf = await (await client.get('/api/auth/csrf')).json();
  assert.equal((await client.post('/api/auth/login', { form: { username, password: fixture.password }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  csrf = await (await client.get('/api/auth/csrf')).json();
  return { client, headers: { [csrf.headerName]: csrf.token } };
}
async function main() {
  const reader = await login(fixture.readerName), writer = await login(fixture.writerName);
  const capabilities = await (await reader.client.get('/api/search/capabilities')).json();
  assert.ok(['mysql-ngram', 'mysql-contains-compat'].includes(capabilities.engine));
  assert.equal(capabilities.fulltext, capabilities.engine === 'mysql-ngram');
  if (retentionMode) {
    const current = await (await reader.client.get(`/api/documents/${fixture.document}`)).json();
    assert.equal(current.contentRevision, fixture.currentRevision);
    assert.equal(hash(current.content), fixture.currentSha256);
    assert.equal(hash(await (await reader.client.post(`/api/documents/${fixture.document}/download`, { headers: reader.headers })).body()), fixture.currentSha256);
    for (const number of [1, 2]) {
      assert.equal((await reader.client.get(`/api/documents/${fixture.document}/versions/${number}`)).status(), 410);
      assert.equal((await reader.client.post(`/api/documents/${fixture.document}/versions/${number}/download`, { headers: reader.headers })).status(), 410);
    }
    assert.equal((await writer.client.get(`/api/documents/${fixture.document}/versions/retention`)).status(), 403);
    const found = await (await reader.client.get('/api/search/fulltext', { params: { q: 'AA', mode: 'exact' } })).json();
    assert.ok(found.items.some(item => item.id === fixture.document));
    const obsolete = await (await reader.client.get('/api/search/fulltext', { params: { q: '住宿标准500元', mode: 'exact' } })).json();
    assert.equal(obsolete.total, 0);
    console.log('Retention tombstones, current segmented text, original bytes, search index and permissions survived restore.');
    return;
  }
  for (const expected of fixture.documents) {
    const current = await (await reader.client.get(`/api/documents/${expected.id}`)).json();
    assert.equal(current.contentRevision, expected.currentRevision);
    assert.equal(hash(current.content), expected.currentContentSha256);
    assert.equal(hash(current.locationsJson), expected.currentLocationsSha256);
    const historical = await (await reader.client.get(`/api/documents/${expected.id}/versions/1`)).json();
    assert.equal(hash(historical.content), expected.historicalContentSha256);
    assert.equal(hash(await (await reader.client.post(`/api/documents/${expected.id}/versions/2/download`, { headers: reader.headers })).body()), expected.originalSha256);
    assert.equal(hash(await (await reader.client.post(`/api/documents/${expected.id}/versions/1/download`, { headers: reader.headers })).body()), expected.historicalOriginalSha256);
  }
  assert.equal((await reader.client.get(`/api/documents/${fixture.failedRevisionDocument}/versions/3`)).status(), 404);
  assert.deepEqual(await (await reader.client.get('/api/tasks')).json(), []);
  const task = (await (await writer.client.get('/api/tasks')).json()).find(item => item.documentId === fixture.failedRevisionDocument && item.revisionNumber === 3);
  assert.equal(task.state, 'QUEUED');
  assert.equal((await writer.client.get(`/api/uploads/${fixture.uploadId}`)).status(), 404);
  const found = await (await reader.client.get('/api/search/fulltext', { params: { q: '500' } })).json();
  assert.ok(found.items.some(item => item.id === fixture.documents[0].id));
  const historical = await (await reader.client.get('/api/search/fulltext', { params: { q: '上限400元', mode: 'exact' } })).json();
  assert.equal(historical.total, 0);
  console.log('Restored current/historical content, original bytes, search index, permissions and transient state verified.');
}
main().catch(error => { console.error(error.message); process.exitCode = 1; }).finally(async () => { for (const client of clients) await client.dispose(); });
