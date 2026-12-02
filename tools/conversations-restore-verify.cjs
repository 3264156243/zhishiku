const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..'), fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/conversations-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const config = Object.fromEntries(fs.readFileSync(process.argv[2], 'utf8').split(/\r?\n/).filter(x => x.includes('=')).map(x => { const i = x.indexOf('='); return [x.slice(0, i), x.slice(i + 1)]; }));
assert.equal(new URL(config['spring.datasource.url'].replace(/^jdbc:/, '')).pathname, '/zhixu_security_test');
let client;
async function main() {
  client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' });
  let csrf = await (await client.get('/api/auth/csrf')).json();
  assert.equal((await client.post('/api/auth/login', { form: { username: fixture.ownerName, password: fixture.ownerPassword }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  const r = await client.get(`/api/conversations/${fixture.id}`); assert.equal(r.status(), 200); assert.deepEqual(await r.json(), fixture.expected);
  const exported = await client.get(`/api/conversations/${fixture.id}/export?version=${fixture.expected.conversation.version}`);
  assert.equal(exported.status(), 200); const text = await exported.text(); assert.ok(text.includes('模拟') && text.includes('摘录已隐藏')); assert.ok(!text.includes('差旅问答授权资料'));
  assert.ok(fixture.expected.turns.length >= 2);
  console.log('Restored conversation persistence and redacted export verified after login.');
}
main().catch(e => { console.error(String(e.stack || e).replaceAll(fixture.ownerPassword, '[redacted]')); process.exitCode = 1; }).finally(async () => { if (client) await client.dispose(); });
