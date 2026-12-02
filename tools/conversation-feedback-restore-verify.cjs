const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/conversation-feedback-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const config = Object.fromEntries(fs.readFileSync(process.argv[2], 'utf8').split(/\r?\n/).filter(x => x.includes('=')).map(x => { const i = x.indexOf('='); return [x.slice(0, i), x.slice(i + 1)]; }));
assert.equal(new URL(config['spring.datasource.url'].replace(/^jdbc:/, '')).pathname, '/zhixu_security_test');
let client;
async function main() {
  client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' });
  const csrf = await (await client.get('/api/auth/csrf')).json();
  assert.equal((await client.post('/api/auth/login', { form: { username: 'admin', password: fixture.ownerPassword }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  const readable = await client.get(fixture.readableUrl); assert.equal(readable.status(), 200);
  assert.deepEqual(await readable.json(), fixture.readable);
  assert.equal((await client.get(fixture.hiddenUrl)).status(), 404);
  assert.equal((await client.get(fixture.hiddenUrl + '?before=10')).status(), 404);
  console.log('Restored feedback current value/history and revoked-source policy verified after login.');
}
main().catch(e => { console.error(String(e.stack || e).replaceAll(fixture.ownerPassword, '[redacted]')); process.exitCode = 1; }).finally(async () => { if (client) await client.dispose(); });
