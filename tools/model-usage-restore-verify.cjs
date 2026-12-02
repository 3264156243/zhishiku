const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/model-usage-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const config = Object.fromEntries(fs.readFileSync(process.argv[2], 'utf8').split(/\r?\n/).filter(line => line.includes('='))
  .map(line => { const offset = line.indexOf('='); return [line.slice(0, offset), line.slice(offset + 1)]; }));
const url = new URL(config['spring.datasource.url'].replace(/^jdbc:/, ''));
assert.equal(url.hostname, '127.0.0.1'); assert.equal(url.port, '3306'); assert.equal(url.pathname, '/zhixu_security_test');
const clients = [];
async function login(username, password) {
  const client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(client);
  const csrf = await (await client.get('/api/auth/csrf')).json();
  assert.equal((await client.post('/api/auth/login', { form: { username, password }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  return client;
}
async function get(client, endpoint) {
  const response = await client.get(endpoint); assert.equal(response.status(), 200); return response.json();
}
async function main() {
  const admin = await login('admin', fixture.adminPassword);
  const user = await login(fixture.userName, fixture.userPassword);
  const base = '/api/admin/model-usage', quota = `${base}/accounts/${fixture.userId}/quota`;
  assert.deepEqual(await get(admin, base + fixture.query), fixture.expectedUsage);
  assert.deepEqual(await get(admin, quota), fixture.expectedQuota);
  assert.deepEqual(await get(user, `/api/conversations/${fixture.conversation}`), fixture.expectedConversation);
  assert.equal((await user.get(base + fixture.query)).status(), 403);
  assert.equal((await user.get(quota)).status(), 403);
  assert.equal((await admin.get(`/api/conversations/${fixture.conversation}`)).status(), 404);
  console.log('Restored usage ledger, quota, conversations and administrator/member privacy verified after login.');
}
main().catch(error => { console.error(String(error.stack || error).replaceAll(fixture.adminPassword, '[redacted]').replaceAll(fixture.userPassword, '[redacted]')); process.exitCode = 1; })
  .finally(async () => { for (const client of clients) await client.dispose(); });
