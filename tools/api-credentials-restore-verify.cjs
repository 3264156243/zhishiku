const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const fixture = JSON.parse(fs.readFileSync(path.resolve(__dirname, '../.local/api-credentials-fixture.json'), 'utf8'));
assert.equal(fixture.schema, 'zhixu_security_test');
let client;
async function main() {
  client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' });
  const endpoint = `/api/open/v1/search?libraryId=${fixture.library}&q=${encodeURIComponent('差旅')}`;
  let response = await client.get(endpoint, { headers: { Authorization: 'Bearer ' + fixture.activeKey } });
  assert.equal(response.status(), 200); assert.equal((await response.json()).data.total, 1);
  response = await client.get(endpoint, { headers: { Authorization: 'Bearer ' + fixture.revokedKey } });
  assert.equal(response.status(), 401);
  response = await client.get(`/api/open/v1/libraries/${fixture.library}/documents/${fixture.document}`, { headers: { Authorization: 'Bearer ' + fixture.activeKey } });
  assert.equal(response.status(), 403);
  assert.equal((await client.get(endpoint)).status(), 401);
  console.log('Restored active and revoked keys, narrowed scope and stateless authentication verified.');
}
main().catch(error => { console.error(String(error.stack || error).replaceAll(fixture.activeKey, '[redacted]').replaceAll(fixture.revokedKey, '[redacted]')); process.exitCode = 1; }).finally(async () => { if (client) await client.dispose(); });
