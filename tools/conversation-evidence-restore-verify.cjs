const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const fixture = JSON.parse(fs.readFileSync(path.join(root, '.local/conversation-evidence-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
const config = Object.fromEntries(fs.readFileSync(process.argv[2], 'utf8').split(/\r?\n/).filter(x => x.includes('=')).map(x => { const i = x.indexOf('='); return [x.slice(0,i), x.slice(i+1)]; }));
assert.equal(new URL(config['spring.datasource.url'].replace(/^jdbc:/, '')).pathname, '/zhixu_security_test');
let client;
async function main() {
  client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' });
  const csrf = await (await client.get('/api/auth/csrf')).json();
  assert.equal((await client.post('/api/auth/login', { form: { username: 'admin', password: fixture.ownerPassword }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  let r = await client.get(`/api/conversations/${fixture.conversation}`); assert.equal(r.status(),200);
  assert.deepEqual(await r.json(),fixture.expected);
  r=await client.get(fixture.readableFeedbackUrl);assert.equal(r.status(),200);assert.deepEqual(await r.json(),fixture.readableFeedback);
  assert.equal((await client.get(fixture.hiddenFeedbackUrl)).status(),404);
  r=await client.get(`/api/conversations/${fixture.conversation}/export?version=${fixture.expected.conversation.version}`);
  assert.equal(r.status(),200);const md=await r.text();assert.ok(md.includes('历史引用全部不可用'));
  assert.ok(!md.includes('差旅证据甲') && !md.includes('差旅证据乙') && !md.includes('restore-mutated'));
  console.log('Restored retry lineage, retrieval snapshots, feedback and revoked-source answer/export policies verified after login.');
}
main().catch(e => { console.error(String(e.stack || e).replaceAll(fixture.ownerPassword, '[redacted]')); process.exitCode=1; }).finally(async () => { if(client) await client.dispose(); });
