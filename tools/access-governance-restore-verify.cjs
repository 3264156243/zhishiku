const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/access-governance-fixture.json'), 'utf8'));
async function main() {
  const client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' });
  try {
    let csrf = await (await client.get('/api/auth/csrf')).json();
    assert.equal((await client.post('/api/auth/login', { form: { username: fixture.editorName, password: fixture.password }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
    csrf = await (await client.get('/api/auth/csrf')).json();
    assert.equal((await client.get(`/api/documents/${fixture.document}`)).status(), 200);
    assert.equal((await client.post(`/api/documents/${fixture.document}/download`, { headers: { [csrf.headerName]: csrf.token } })).status(), 403);
    const response = await client.get('/api/access-requests/mine'); assert.equal(response.status(), 200);
    const records = (await response.json()).items;
    assert.equal(records.find(r => r.id === fixture.expiredRequest).state, 'EXPIRED');
    assert.equal(records.find(r => r.id === fixture.liveRequest).state, 'APPROVED');
    assert.equal((await client.get('/api/admin/user-groups')).status(), 403);
    console.log('Restored grants verified through authenticated requests: live read, denied download, expired state and administration isolation.');
  } finally { await client.dispose(); }
}
main().catch(error => { console.error(String(error.stack || error).replaceAll(fixture.password, '[redacted]')); process.exitCode = 1; });
