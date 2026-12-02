const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/metadata-restore-fixture.json'), 'utf8'));
const clients = [];

async function login(username, password) {
  const client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' });
  clients.push(client);
  const csrf = await (await client.get('/api/auth/csrf')).json();
  assert.equal((await client.post('/api/auth/login', {
    form: { username, password }, headers: { [csrf.headerName]: csrf.token },
  })).status(), 200);
  return client;
}
async function get(client, url) {
  const response = await client.get(url);
  assert.equal(response.status(), 200, url);
  return response.json();
}
const fields = ['title', 'source', 'attribution', 'effectiveFrom', 'expiresAt', 'replacementDocumentId', 'updatedAt', 'version'];
const selected = metadata => Object.fromEntries(fields.map(field => [field, metadata[field]]));

async function main() {
  const owner = await login(fixture.ownerName, fixture.ownerPassword);
  const reader = await login(fixture.readerName, fixture.password);
  const metadata = await get(owner, `/api/documents/${fixture.document}/metadata`);
  assert.deepEqual(selected(metadata), selected(fixture.expectedMetadata));
  const readerMetadata = await get(reader, `/api/documents/${fixture.document}/metadata`);
  assert.deepEqual(selected(readerMetadata), selected(fixture.expectedMetadata));
  assert.equal(readerMetadata.canEdit, false);
  assert.equal(readerMetadata.canManageValidity, false);
  const restricted = await get(reader, `/api/documents/${fixture.restrictedSource}/metadata`);
  assert.equal(restricted.replacementRestricted, true);
  assert.equal(restricted.replacementDocumentId, null);
  assert.equal(restricted.replacementTitle, null);
  assert.equal((await reader.get(`/api/documents/${fixture.secretTarget}`)).status(), 404);
  const parameters = new URLSearchParams({ q: '制度验证', pageSize: '50' });
  if (fixture.library !== undefined) parameters.set('libraryId', String(fixture.library));
  const active = await get(reader, '/api/search/fulltext?' + parameters);
  assert.ok(active.items.some(item => item.id === fixture.document));
  assert.ok(active.items.every(item => ![fixture.futureDocument, fixture.expiredDocument, fixture.oldDocument].includes(item.id)));
  parameters.set('includeInactive', 'true');
  const history = await get(reader, '/api/search/fulltext?' + parameters);
  for (const [id, state] of [[fixture.futureDocument, 'NOT_YET_EFFECTIVE'], [fixture.expiredDocument, 'EXPIRED'], [fixture.oldDocument, 'SUPERSEDED']]) {
    assert.equal(history.items.find(item => item.id === id)?.validityState, state);
  }
  assert.ok(history.items.every(item => item.id !== fixture.secretTarget));
  const document = await get(reader, `/api/documents/${fixture.document}`);
  assert.equal(document.sha256, fixture.contentSha256);
  assert.equal(document.title, fixture.currentTitle);
  assert.equal((await reader.get(`/api/documents/${fixture.oldDocument}`)).status(), 200);
  console.log('Restored metadata, validity, replacement privacy, search states and content hashes verified.');
}
main().catch(error => {
  let message = String(error.message);
  for (const secret of [fixture.password, fixture.ownerPassword]) if (secret) message = message.replaceAll(secret, '[redacted]');
  console.error(message);
  process.exitCode = 1;
}).finally(async () => { for (const client of clients) await client.dispose(); });
