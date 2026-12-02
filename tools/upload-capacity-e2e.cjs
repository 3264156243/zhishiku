const { chromium, request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const configuration = Object.fromEntries(fs.readFileSync(path.join(root, '.local/e2e.properties'), 'utf8').split(/\r?\n/)
  .filter(line => line.includes('=')).map(line => { const index = line.indexOf('='); return [line.slice(0, index), line.slice(index + 1)]; }));
const database = new URL(configuration['spring.datasource.url'].replace(/^jdbc:/, ''));
assert.equal(database.hostname, '127.0.0.1');
assert.equal(database.port, '3306');
assert.equal(database.pathname, '/zhixu_security_test', 'Capacity checks require the disposable test schema');
const BASE = 'http://127.0.0.1:8081';
const CHUNK = 4 * 1024 * 1024;
const MAX_FILE = 100 * 1024 * 1024;
const PDF_HEADER = Buffer.from('%PDF-capacity-fixture\n', 'ascii');
const checks = [];
const metrics = {};
let context, browser, page, memoryTimer;
let peakNodeRss = process.memoryUsage().rss;
const sha = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
const passed = name => checks.push({ name, result: 'passed' });
function chunkFor(number, size, pdf = false, byte = 65) {
  const bytes = Buffer.alloc(Math.min(CHUNK, size - number * CHUNK), byte);
  if (pdf && number === 0) PDF_HEADER.copy(bytes);
  return bytes;
}
function fileSha(size, pdf = false, byte = 65) {
  const digest = crypto.createHash('sha256');
  for (let number = 0; number < Math.ceil(size / CHUNK); number++) digest.update(chunkFor(number, size, pdf, byte));
  return digest.digest('hex');
}
async function until(predicate, label, milliseconds = 90000) {
  const deadline = Date.now() + milliseconds;
  while (Date.now() < deadline) { if (await predicate()) return; await new Promise(resolve => setTimeout(resolve, 200)); }
  throw new Error('Timed out waiting for ' + label);
}
async function main() {
  const started = Date.now();
  memoryTimer = setInterval(() => { peakNodeRss = Math.max(peakNodeRss, process.memoryUsage().rss); }, 250);
  context = await request.newContext({ baseURL: BASE, timeout: 120000 });
  let csrf = await (await context.get('/api/auth/csrf')).json();
  assert.equal((await context.post('/api/auth/login', { form: { username: 'admin', password: configuration['knowledge.bootstrap.password'] }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  csrf = await (await context.get('/api/auth/csrf')).json();
  const headers = { [csrf.headerName]: csrf.token };
  const cookie = (await context.storageState()).cookies.filter(item => item.domain === '127.0.0.1').map(item => `${item.name}=${item.value}`).join('; ');
  const nativeHeaders = { ...headers, Cookie: cookie };
  const mutate = async (method, url, data) => context[method](url, { headers, data });
  async function createLibrary(name) {
    const response = await mutate('post', '/api/libraries', { name, description: '单独容量及批量验证' }); assert.equal(response.status(), 200); return (await response.json()).id;
  }
  async function libraryState(id) { return (await (await context.get('/api/libraries')).json()).find(item => item.id === id); }
  async function begin(library, filename, size, digest) {
    const response = await mutate('post', `/api/libraries/${library}/uploads`, { filename, byteSize: size, sha256: digest });
    assert.equal(response.status(), 200, filename + ' begin'); return response.json();
  }
  async function put(session, number, bytes) {
    const response = await fetch(`${BASE}/api/uploads/${session.id}/chunks/${number}`, { method: 'PUT', headers: { ...nativeHeaders, 'X-Chunk-SHA256': sha(bytes), 'Content-Type': 'application/octet-stream' }, body: bytes, signal: AbortSignal.timeout(120000) });
    const status = response.status; await response.text(); return status;
  }
  async function complete(session) {
    const response = await mutate('post', `/api/uploads/${session.id}/complete`); assert.equal(response.status(), 200, 'complete'); return (await response.json()).id;
  }
  async function downloadDigest(document) {
    const response = await fetch(`${BASE}/api/documents/${document}/download`, { method: 'POST', headers: nativeHeaders, signal: AbortSignal.timeout(120000) });
    assert.equal(response.status, 200, 'controlled download'); assert.ok(response.headers.get('cache-control').includes('no-store'));
    const digest = crypto.createHash('sha256'); let bytes = 0;
    for await (const block of response.body) { digest.update(block); bytes += block.length; }
    return { bytes, sha256: digest.digest('hex') };
  }
  const largeLibrary = await createLibrary('100MiB传输边界验证库');
  const fullSha = fileSha(MAX_FILE, true);
  const session = await begin(largeLibrary, '最大边界.pdf', MAX_FILE, fullSha);
  assert.equal(session.chunkSize, CHUNK); assert.equal(session.chunkCount, 25);
  const reused = await begin(largeLibrary, '最大边界.pdf', MAX_FILE, fullSha); assert.equal(reused.id, session.id);
  assert.equal((await libraryState(largeLibrary)).reservedBytes, MAX_FILE);
  passed('精确100MiB形成25个4MiB分片，同一上传恢复复用预占容量');
  const uploadStarted = Date.now();
  for (let number = 0; number < session.chunkCount; number++) {
    assert.equal(await put(session, number, chunkFor(number, MAX_FILE, true)), 200, 'large chunk ' + number);
  }
  assert.equal((await (await context.get(`/api/uploads/${session.id}`)).json()).received.length, 25);
  const document = await complete(session);
  metrics.hundredMiBUploadAndMergeMilliseconds = Date.now() - uploadStarted;
  assert.equal(await complete(session), document);
  const largeState = await libraryState(largeLibrary); assert.equal(largeState.usedBytes, MAX_FILE); assert.equal(largeState.reservedBytes, 0);
  passed('100MiB真实HTTP上传及合并完成，重复完成保持单文档与单次容量计量');
  // The PDF-shaped synthetic bytes exercise transfer and storage. Stop its parser task promptly.
  for (let attempt = 0; attempt < 8; attempt++) {
    const task = (await (await context.get('/api/tasks')).json()).find(item => item.documentId === document && item.revisionNumber === 0);
    assert.ok(task);
    if (['FAILED', 'CANCELLED', 'SUCCEEDED'].includes(task.state)) { metrics.syntheticFileTaskState = task.state; break; }
    const cancellation = await mutate('post', `/api/tasks/${task.id}/cancel`, { version: task.version });
    assert.ok([200, 409].includes(cancellation.status()));
    if (cancellation.status() === 200) { metrics.syntheticFileTaskState = 'CANCELLED'; break; }
  }
  assert.ok(metrics.syntheticFileTaskState);
  const downloadStarted = Date.now();
  assert.deepEqual(await downloadDigest(document), { bytes: MAX_FILE, sha256: fullSha });
  metrics.hundredMiBDownloadMilliseconds = Date.now() - downloadStarted;
  passed('受控100MiB原件下载通过流式SHA256与大小校验');
  const oversized = await mutate('post', `/api/libraries/${largeLibrary}/uploads`, { filename: '超限一字节.pdf', byteSize: MAX_FILE + 1, sha256: 'a'.repeat(64) });
  assert.equal(oversized.status(), 400); assert.equal((await libraryState(largeLibrary)).reservedBytes, 0);
  const fullQuota = await mutate('post', `/api/libraries/${largeLibrary}/uploads`, { filename: '满额后.txt', byteSize: 1, sha256: sha(Buffer.from('Z')) }); assert.equal(fullQuota.status(), 409);
  passed('100MiB加一字节被拒绝，已满库的新上传受容量约束');

  const tailLibrary = await createLibrary('分片尾片边界验证库');
  const tailSize = CHUNK + 1;
  const tailSha = fileSha(tailSize, false, 66);
  const tail = await begin(tailLibrary, '尾片边界.txt', tailSize, tailSha); assert.equal(tail.chunkCount, 2);
  assert.equal(await put(tail, 1, Buffer.from('BB')), 413);
  assert.deepEqual((await (await context.get(`/api/uploads/${tail.id}`)).json()).received, []);
  assert.equal(await put(tail, 0, chunkFor(0, tailSize, false, 66)), 200);
  assert.equal(await put(tail, 1, Buffer.from('B')), 200);
  const tailDocument = await complete(tail);
  assert.deepEqual(await downloadDigest(tailDocument), { bytes: tailSize, sha256: tailSha });
  assert.equal((await (await context.get(`/api/documents/${tailDocument}`)).json()).content.length, tailSize);
  passed('4MiB加一字节尾片准确合并，长度异常拒绝，正文与原件完整');

  const concurrentLibrary = await createLibrary('并发预占容量验证库');
  const initial = await libraryState(concurrentLibrary);
  assert.equal((await mutate('put', `/api/libraries/${concurrentLibrary}/settings`, { name: initial.name, description: initial.description, quotaBytes: 6 * 1024 * 1024, version: initial.version })).status(), 200);
  const reservations = await Promise.all([mutate('post', `/api/libraries/${concurrentLibrary}/uploads`, { filename: '并发甲.txt', byteSize: CHUNK, sha256: 'a'.repeat(64) }), mutate('post', `/api/libraries/${concurrentLibrary}/uploads`, { filename: '并发乙.txt', byteSize: CHUNK, sha256: 'b'.repeat(64) })]);
  assert.deepEqual(reservations.map(response => response.status()).sort(), [200, 409]);
  assert.equal((await libraryState(concurrentLibrary)).reservedBytes, CHUNK);
  for (const response of reservations) if (response.status() === 200) { const active = await response.json(); assert.equal((await mutate('delete', `/api/uploads/${active.id}`)).status(), 200); }
  assert.equal((await libraryState(concurrentLibrary)).reservedBytes, 0);
  passed('6MiB配额下并发4MiB预占仅一项成功，取消后释放');

  const failedLibrary = await createLibrary('失败与取消释放验证库');
  const invalid = await begin(failedLibrary, '完整校验失败.txt', 2048, '0'.repeat(64));
  assert.equal(await put(invalid, 0, Buffer.alloc(2048, 67)), 200);
  assert.equal((await mutate('post', `/api/uploads/${invalid.id}/complete`)).status(), 409);
  assert.equal((await libraryState(failedLibrary)).reservedBytes, 2048);
  assert.deepEqual(await (await context.get(`/api/libraries/${failedLibrary}/documents`)).json(), []);
  assert.equal((await mutate('delete', `/api/uploads/${invalid.id}`)).status(), 200);
  assert.equal((await mutate('delete', `/api/uploads/${invalid.id}`)).status(), 200);
  const cancelled = await (await context.get(`/api/uploads/${invalid.id}`)).json(); assert.equal(cancelled.state, 'CANCELLED'); assert.deepEqual(cancelled.received, []); assert.equal((await libraryState(failedLibrary)).reservedBytes, 0);
  passed('完整校验失败保持可取消状态，取消及重复取消后容量和分片记录归零');

  const batchLibrary = await createLibrary('两批二十份资料验证库');
  browser = await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  await page.goto('http://127.0.0.1:5174'); await page.getByLabel('账号', { exact: true }).fill('admin'); await page.getByLabel('密码', { exact: true }).fill(configuration['knowledge.bootstrap.password']); await page.getByRole('button', { name: /^登\s*录$/ }).click(); await page.getByRole('heading', { name: /^你好，/ }).waitFor();
  await page.getByRole('button', { name: '知识库', exact: true }).click(); await page.getByRole('button', { name: /两批二十份资料验证库/ }).click();
  const batchStarted = Date.now(); let expectedBytes = 0; const expectedFiles = [];
  for (let batch = 0; batch < 2; batch++) {
    const files = Array.from({ length: 10 }, (_, index) => ({ name: `批次${batch + 1}资料${index + 1}.txt`, mimeType: 'text/plain', buffer: Buffer.from(`第${batch + 1}批第${index + 1}份企业资料，逐文件核对。`) }));
    expectedFiles.push(...files); expectedBytes += files.reduce((sum, file) => sum + file.buffer.length, 0);
    await page.locator('.upload-panel input[type=file]').first().setInputFiles(files);
    await until(async () => (await (await context.get(`/api/libraries/${batchLibrary}/documents`)).json()).length === (batch + 1) * 10, 'batch ' + (batch + 1));
    await until(async () => await page.locator('.upload-panel').getByText('已导入', { exact: true }).count() === (batch + 1) * 10, 'UI batch completion');
  }
  metrics.twentySmallFilesMilliseconds = Date.now() - batchStarted;
  const documents = await (await context.get(`/api/libraries/${batchLibrary}/documents`)).json(); assert.equal(documents.length, 20);
  for (const expected of expectedFiles) { const item = documents.find(document => document.filename === expected.name); assert.ok(item); const actual = await (await context.get(`/api/documents/${item.id}`)).json(); assert.equal(actual.content, expected.buffer.toString('utf8')); }
  const batchState = await libraryState(batchLibrary); assert.equal(batchState.usedBytes, expectedBytes); assert.equal(batchState.reservedBytes, 0); assert.deepEqual(await (await context.get(`/api/libraries/${batchLibrary}/uploads`)).json(), []);
  passed('产品界面两批各10份文件共20份成功，逐份内容、状态及总容量一致');
  assert.deepEqual(errors, []);
  await until(async () => await page.locator('.ant-message-notice').count() <= 3, 'bounded notification exit animations', 1000);
  passed('容量与批量上传界面无未处理浏览器异常，提示同时最多3条');
  await page.screenshot({ path: path.join(root, 'docs/evidence/capacity-batch-desktop.png'), fullPage: true });
  metrics.totalMilliseconds = Date.now() - started;
  metrics.peakMeasuredNodeRssBytes = peakNodeRss;
  const summary = { date: '2026-11-14', database: 'zhixu_security_test', passed: checks.length, failed: 0, checks, metrics, largeFileBytes: MAX_FILE, chunkSize: CHUNK, largeFileChunks: 25, uiBatchSize: 10, uiTotalFiles: 20, syntheticPdfPurpose: 'Transfer and private original storage', serverDownloadMemoryModel: 'Verified object source, two-pass I/O, synchronous 64KiB buffer; production heap profile pending', productionThroughputEvaluation: 'pending' };
  fs.writeFileSync(path.join(root, 'docs/evidence/upload-capacity-e2e-summary.json'), JSON.stringify(summary, null, 2));
  console.log(checks.length + ' capacity and batch upload checks passed.');
}
main().catch(async error => { if (page) await page.screenshot({ path: path.join(root, '.local/upload-capacity-failure.png'), fullPage: true }).catch(() => {}); console.error(String(error.message).replaceAll(configuration['knowledge.bootstrap.password'], '[redacted]')); process.exitCode = 1; }).finally(async () => { if (memoryTimer) clearInterval(memoryTimer); if (browser) await browser.close(); if (context) await context.dispose(); });
