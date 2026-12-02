// Real paused HTTP clients. Only the dedicated disposable schema is permitted.
const { request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), crypto = require('crypto'), http = require('http'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..'), base = 'http://127.0.0.1:8081';
const config = Object.fromEntries(fs.readFileSync(path.join(root, '.local/e2e.properties'), 'utf8').split(/\r?\n/).filter(line => line.includes('=')).map(line => { const n = line.indexOf('='); return [line.slice(0, n), line.slice(n + 1)]; }));
const database = new URL(config['spring.datasource.url'].replace(/^jdbc:/, ''));
assert.equal(database.hostname, '127.0.0.1'); assert.equal(database.port, '3306'); assert.equal(database.pathname, '/zhixu_security_test');
const password = 'Qa1!' + crypto.randomBytes(24).toString('base64url');
const checks = [], contexts = [], held = [];
const passed = name => checks.push({ name, result: 'passed' });
const sha = data => crypto.createHash('sha256').update(data).digest('hex');
async function until(predicate, label, milliseconds = 15000) { const end = Date.now() + milliseconds; while (Date.now() < end) { if (await predicate()) return; await new Promise(resolve => setTimeout(resolve, 100)); } throw new Error('Timed out: ' + label); }
async function login(username, secret) {
  const context = await request.newContext({ baseURL: base, timeout: 20000 }); contexts.push(context);
  let csrf = await (await context.get('/api/auth/csrf')).json();
  assert.equal((await context.post('/api/auth/login', { form: { username, password: secret }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  csrf = await (await context.get('/api/auth/csrf')).json();
  const headers = { [csrf.headerName]: csrf.token };
  const cookie = (await context.storageState()).cookies.filter(item => item.domain === '127.0.0.1').map(item => `${item.name}=${item.value}`).join('; ');
  return { context, headers, nativeHeaders: { ...headers, Cookie: cookie } };
}
async function mutate(actor, method, url, data) { const response = await actor.context[method](url, { headers: actor.headers, data }); assert.ok(response.ok(), `${method} ${url}: ${response.status()}`); return response; }
function stalled(actor, endpoint) {
  let response, stopped = false;
  const transfer = { close() { stopped = true; if (response) response.destroy(); transfer.outgoing?.destroy(); } };
  transfer.headers = new Promise((resolve, reject) => {
    const outgoing = http.request(base + endpoint, { method: 'POST', headers: actor.nativeHeaders }, incoming => { response = incoming; incoming.pause(); resolve(incoming); });
    transfer.outgoing = outgoing;
    outgoing.on('error', error => { if (!stopped) reject(error); });
    outgoing.setTimeout(20000, () => outgoing.destroy(new Error('Held download timed out')));
    outgoing.end();
  });
  // Install a rejection handler even when waiting for the other held transfer first.
  transfer.headers.catch(() => {});
  held.push(transfer); return transfer;
}
async function main() {
  const owner = await login('admin', config['knowledge.bootstrap.password']);
  for (const username of ['qa_download_peer', 'qa_download_probe']) await mutate(owner, 'post', '/api/admin/users', { username, displayName: username, password });
  const users = await (await owner.context.get('/api/admin/users')).json();
  const peer = await login('qa_download_peer', password), probe = await login('qa_download_probe', password);
  const library = (await (await mutate(owner, 'post', '/api/libraries', { name: '下载慢连接准入验证', description: '仅传输样本，不作解析或生产吞吐结论' })).json()).id;
  await mutate(owner, 'put', `/api/libraries/${library}/members`, { userId: users.find(item => item.username === 'qa_download_peer').id, role: 'REVIEWER', canDownload: true });
  const bytes = 32 * 1024 * 1024, chunkSize = 4 * 1024 * 1024;
  function chunk(index) { const value = Buffer.alloc(chunkSize, 65); if (index === 0) Buffer.from('%PDF-slow-client-fixture\n').copy(value); return value; }
  const digest = crypto.createHash('sha256'); for (let n = 0; n < bytes / chunkSize; n++) digest.update(chunk(n));
  const expected = digest.digest('hex');
  const session = await (await mutate(owner, 'post', `/api/libraries/${library}/uploads`, { filename: '慢连接样本.pdf', byteSize: bytes, sha256: expected })).json();
  for (let n = 0; n < session.chunkCount; n++) {
    const value = chunk(n), response = await fetch(`${base}/api/uploads/${session.id}/chunks/${n}`, { method: 'PUT', headers: { ...owner.nativeHeaders, 'X-Chunk-SHA256': sha(value), 'Content-Type': 'application/octet-stream' }, body: value });
    assert.equal(response.status, 200); await response.arrayBuffer();
  }
  const document = (await (await mutate(owner, 'post', `/api/uploads/${session.id}/complete`)).json()).id;
  // Cancel the deliberately synthetic PDF parser task. Download authorization remains real.
  for (let attempt = 0; attempt < 8; attempt++) {
    const task = (await (await owner.context.get('/api/tasks')).json()).find(item => item.documentId === document && item.revisionNumber === 0);
    if (!task || ['CANCELLED', 'SUCCEEDED', 'FAILED'].includes(task.state)) break;
    const cancellation = await owner.context.post(`/api/tasks/${task.id}/cancel`, { headers: owner.headers, data: { version: task.version } });
    assert.ok([200, 409].includes(cancellation.status()));
    if (cancellation.status() === 200) break;
  }
  const first = stalled(owner, `/api/documents/${document}/download`);
  const firstResponse = await first.headers;
  assert.equal(firstResponse.statusCode, 200); assert.equal(Number(firstResponse.headers['content-length']), bytes);
  const accountRejected = await owner.context.post(`/api/documents/${document}/versions/1/download`, { headers: owner.headers });
  assert.equal(accountRejected.status(), 429); assert.ok(Number(accountRejected.headers()['retry-after']) > 0);
  passed('真实暂停读取的当前原件占用单账号许可，历史入口共享额度并返回429及Retry-After');
  const second = stalled(peer, `/api/documents/${document}/download`);
  let overloaded;
  await until(async () => { overloaded = await probe.context.post('/api/documents/0/download', { headers: probe.headers }); return overloaded.status() === 429; }, 'global admission saturation');
  assert.ok(Number(overloaded.headers()['retry-after']) > 0);
  passed('不同账号占用全局两个许可，第三账号请求在进入下载业务前受到限制');
  const healthStarted = performance.now();
  assert.equal((await probe.context.get('/api/notes')).status(), 200);
  const otherApiMilliseconds = performance.now() - healthStarted;
  passed('两个慢下载占用期间，其他已登录业务请求仍可获取连接并完成');
  first.close();
  const secondResponse = await second.headers; assert.equal(secondResponse.statusCode, 200);
  second.close();
  await until(async () => { const result = await owner.context.post('/api/documents/0/download', { headers: owner.headers }); return result.status() === 404; }, 'first account permit release');
  await until(async () => { const result = await peer.context.post('/api/documents/0/download', { headers: peer.headers }); return result.status() === 404; }, 'second account permit release');
  passed('客户端断开后当前与等待下载均退出，许可可再次使用，未授权资源继续404隐藏');
  const response = await fetch(`${base}/api/documents/${document}/download`, { method: 'POST', headers: owner.nativeHeaders, signal: AbortSignal.timeout(20000) });
  assert.equal(response.status, 200); const received = crypto.createHash('sha256'); let count = 0;
  for await (const part of response.body) { received.update(part); count += part.length; }
  assert.equal(count, bytes); assert.equal(received.digest('hex'), expected);
  passed('释放许可后正常32MiB原件下载成功且大小与SHA256保持一致');
  const result = { date: '2026-11-14', database: 'zhixu_security_test', passed: checks.length, failed: 0, checks,
    metrics: { syntheticTransferBytes: bytes, globalLimit: 2, perAccountLimit: 1, otherApiMilliseconds },
    scope: 'real paused HTTP clients; not a hard blocked-write timeout or production throughput benchmark' };
  fs.writeFileSync(path.join(root, 'docs/evidence/download-admission-e2e-summary.json'), JSON.stringify(result, null, 2));
  console.log(checks.length + ' real HTTP download admission checks passed.');
}
main().catch(error => { console.error(String(error.stack || error.message).replaceAll(password, '[redacted]').replaceAll(config['knowledge.bootstrap.password'], '[redacted]')); process.exitCode = 1; }).finally(async () => { for (const transfer of held) transfer.close(); for (const context of contexts) await context.dispose(); });
