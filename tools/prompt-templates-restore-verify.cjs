const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/prompt-templates-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const config = Object.fromEntries(fs.readFileSync(process.argv[2], 'utf8').split(/\r?\n/).filter(line => line.includes('='))
  .map(line => { const offset = line.indexOf('='); return [line.slice(0, offset), line.slice(offset + 1)]; }));
assert.equal(new URL(config['spring.datasource.url'].replace(/^jdbc:/, '')).pathname, '/zhixu_security_test');
const clients = [];
async function login(username, password) {
  const client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(client);
  const csrf = await (await client.get('/api/auth/csrf')).json();
  assert.equal((await client.post('/api/auth/login', { form: { username, password }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  return client;
}
async function get(client, url) {
  const response = await client.get(url); assert.equal(response.status(), 200); return response.json();
}
async function main() {
  const admin = await login('admin', fixture.adminPassword);
  const user = await login(fixture.userName, fixture.userPassword);
  const base = '/api/admin/prompt-templates/QA';
  assert.deepEqual(await get(admin, base), fixture.expectedTemplate);
  assert.deepEqual(await get(admin, base + '/revisions?size=50'), fixture.expectedHistory);
  assert.deepEqual(await get(admin, base + '/revisions/1'), fixture.expectedRevision);
  assert.deepEqual(await get(admin, '/api/admin/prompt-templates/WRITING'), fixture.expectedWriting);
  const conversation = await get(user, `/api/conversations/${fixture.conversation}`);
  assert.deepEqual(conversation, fixture.expectedConversation);
  assert.equal((await user.get(base)).status(), 403);
  assert.equal((await user.get(base + '/revisions/1')).status(), 403);
  assert.equal((await admin.get(`/api/conversations/${fixture.conversation}`)).status(), 404);
  const exported = await user.get(`/api/conversations/${fixture.conversation}/export?version=${conversation.conversation.version}`);
  assert.equal(exported.status(), 200);
  const markdown = await exported.text();
  assert.ok(markdown.includes('PUBLISHED V12') && !markdown.includes('privatesentinel') && !markdown.includes('restore-mutated'));
  console.log('Restored template draft, published versions, active pointers and historical conversation bindings verified after login.');
}
main().catch(error => { console.error(String(error.stack || error).replaceAll(fixture.adminPassword, '[redacted]').replaceAll(fixture.userPassword, '[redacted]')); process.exitCode = 1; })
  .finally(async () => { for (const client of clients) await client.dispose(); });
