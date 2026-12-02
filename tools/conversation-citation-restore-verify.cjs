const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/conversation-citation-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const config = Object.fromEntries(fs.readFileSync(process.argv[2], 'utf8').split(/\r?\n/).filter(line => line.includes('='))
  .map(line => { const offset = line.indexOf('='); return [line.slice(0, offset), line.slice(offset + 1)]; }));
assert.equal(new URL(config['spring.datasource.url'].replace(/^jdbc:/, '')).pathname, '/zhixu_security_test');
let client;
async function main() {
  client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' });
  const csrf = await (await client.get('/api/auth/csrf')).json();
  const login = await client.post('/api/auth/login', { form: { username: 'admin', password: fixture.ownerPassword },
    headers: { [csrf.headerName]: csrf.token } });
  assert.equal(login.status(), 200);
  let response = await client.get(`/api/conversations/${fixture.conversation}`);
  assert.equal(response.status(), 200);
  assert.deepEqual(await response.json(), fixture.expected);
  response = await client.get(fixture.readableCitationUrl);
  assert.equal(response.status(), 200);
  assert.deepEqual(await response.json(), fixture.readableCitation);
  assert.equal((await client.get(fixture.hiddenCitationUrl)).status(), 404);
  response = await client.get(`/api/conversations/${fixture.conversation}/export?version=${fixture.expected.conversation.version}`);
  assert.equal(response.status(), 200);
  const markdown = await response.text();
  assert.ok(markdown.includes('销售表\\!A2:B2'));
  assert.ok(!markdown.includes('三页制度') && !markdown.includes('restore-mutated'));
  console.log('Restored source positions, exact excerpts, conversation details and revoked-source access verified after login.');
}
main().catch(error => {
  console.error(String(error.stack || error).replaceAll(fixture.ownerPassword, '[redacted]'));
  process.exitCode = 1;
}).finally(async () => { if (client) await client.dispose(); });
