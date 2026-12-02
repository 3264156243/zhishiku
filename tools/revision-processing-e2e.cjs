const { chromium, request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const config = Object.fromEntries(fs.readFileSync(path.join(root, '.local/e2e.properties'), 'utf8').split(/\r?\n/).filter(line => line.includes('=')).map(line => { const i = line.indexOf('='); return [line.slice(0, i), line.slice(i + 1)]; }));
const clients = [], checks = [];
let browser, page;
const hash = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
const passed = name => checks.push({ name, result: 'passed' });
async function until(predicate, label) {
  const deadline = Date.now() + 90000;
  while (Date.now() < deadline) { if (await predicate()) return; await new Promise(resolve => setTimeout(resolve, 250)); }
  throw new Error('Timed out waiting for ' + label);
}
async function client(username, password) {
  const context = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(context);
  let csrf = await (await context.get('/api/auth/csrf')).json();
  assert.equal((await context.post('/api/auth/login', { form: { username, password }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  csrf = await (await context.get('/api/auth/csrf')).json();
  return { context, headers: { [csrf.headerName]: csrf.token } };
}
async function mutate(actor, url, data) { const response = await actor.context.post(url, { headers: actor.headers, data }); assert.equal(response.status(), 200, url); return response; }
async function main() {
  const admin = await client('admin', config['knowledge.bootstrap.password']);
  const password = 'Qa1!' + crypto.randomBytes(24).toString('base64url');
  const writerName = 'qa_writer_revision', readerName = 'qa_reader_revision';
  for (const username of [writerName, readerName]) await mutate(admin, '/api/admin/users', { username, displayName: username, password });
  const users = await (await admin.context.get('/api/admin/users')).json();
  const writer = await client(writerName, password), reader = await client(readerName, password);
  const library = (await (await mutate(admin, '/api/libraries', { name: '复杂格式修订验证库', description: '独立审批与恢复演练' })).json()).id;
  for (const [username, role] of [[writerName, 'REVIEWER'], [readerName, 'READER']]) assert.equal((await admin.context.put(`/api/libraries/${library}/members`, { headers: admin.headers, data: { userId: users.find(user => user.username === username).id, role, canDownload: true } })).status(), 200);
  const originals = [], documents = [];
  browser = await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  for (const [filename, expected] of [['制度.docx', '差旅住宿上限500元'], ['文字.pdf', 'Travel policy 500'], ['标准.xlsx', 'A1:B1=住宿500元'], ['培训.pptx', '研发知识分享流程'], ['扫描.png', '500'], ['扫描.jpg', '500'], ['扫描.pdf', '500']]) {
    const old = Buffer.from('原发布制度-' + filename + '-上限400元');
    const response = await writer.context.post(`/api/libraries/${library}/documents`, { headers: writer.headers, multipart: { file: { name: filename + '.txt', mimeType: 'text/plain', buffer: old } } });
    assert.equal(response.status(), 200); const id = (await response.json()).id;
    await mutate(writer, `/api/documents/${id}/transition`, { version: 0, action: 'submit' });
    await mutate(admin, `/api/documents/${id}/transition`, { version: 1, action: 'approve' });
    const bytes = fs.readFileSync(path.join(root, '.local/parser-fixtures', filename));
    if (filename === '制度.docx') {
      await page.goto('http://127.0.0.1:5174');
      await page.getByLabel('账号', { exact: true }).fill(writerName); await page.getByLabel('密码', { exact: true }).fill(password);
      await page.getByRole('button', { name: /^登\s*录$/ }).click();
      await page.getByRole('button', { name: '知识库', exact: true }).click(); await page.getByRole('button', { name: /复杂格式修订验证库/ }).click();
      await page.getByRole('button', { name: filename, exact: true }).click();
      await page.getByRole('button', { name: '内容版本', exact: true }).click();
      const modal = page.getByRole('dialog', { name: '内容版本', exact: true });
      await modal.getByLabel('修订说明', { exact: true }).fill('Office修订解析联调');
      await modal.locator('input[type=file]').setInputFiles(path.join(root, '.local/parser-fixtures', filename));
    } else {
      const result = await writer.context.post(`/api/documents/${id}/versions`, { headers: writer.headers, multipart: { currentVersion: '2', note: '多格式解析验证', file: { name: filename, mimeType: 'application/octet-stream', buffer: bytes } } }); assert.equal(result.status(), 200, filename);
    }
    await until(async () => {
      const versions = await (await writer.context.get(`/api/documents/${id}/versions`)).json();
      const revision = versions.find(item => item.number === 2);
      if (revision?.parseState === 'FAILED') throw new Error(filename + ' revision parse failed');
      assert.equal((await (await reader.context.get(`/api/documents/${id}`)).json()).content, old.toString());
      return revision?.parseState === 'READY';
    }, filename + ' revision');
    const versions = await (await writer.context.get(`/api/documents/${id}/versions`)).json();
    const candidate = versions.find(item => item.number === 2);
    assert.equal((await reader.context.get(`/api/documents/${id}/versions/2`)).status(), 404);
    assert.ok(!(await (await reader.context.get('/api/tasks')).json()).some(task => task.documentId === id));
    const preview = await (await writer.context.get(`/api/documents/${id}/versions/2`)).json();
    assert.ok(preview.content.includes(expected), filename); assert.ok(JSON.parse(preview.locationsJson).length > 0);
    if (filename === '制度.docx') {
      const modal = page.getByRole('dialog', { name: '内容版本', exact: true });
      await modal.getByRole('button', { name: '修订送审', exact: true }).click();
      await until(async () => (await (await writer.context.get(`/api/documents/${id}/versions`)).json()).find(item => item.number === 2).state === 'PENDING', 'UI submission');
      await modal.getByRole('button', { name: '修订送审', exact: true }).waitFor({ state: 'hidden' });
      await page.screenshot({ path: path.join(root, 'docs/evidence/file-revision-desktop.png'), fullPage: true });
      await modal.locator('.ant-modal-close').click(); await page.locator('.ant-drawer-close').click();
      passed('浏览器上传DOCX修订、解析完成和送审操作');
    } else await mutate(writer, `/api/documents/${id}/versions/2/transition`, { version: candidate.version, action: 'submit' });
    const pending = (await (await admin.context.get(`/api/documents/${id}/versions`)).json()).find(item => item.number === 2);
    assert.equal((await writer.context.post(`/api/documents/${id}/versions/2/transition`, { headers: writer.headers, data: { version: pending.version, action: 'approve' } })).status(), 403);
    await mutate(admin, `/api/documents/${id}/versions/2/transition`, { version: pending.version, action: 'approve' });
    assert.equal((await (await reader.context.get(`/api/documents/${id}`)).json()).content, preview.content);
    assert.equal((await (await reader.context.get(`/api/documents/${id}/versions/1`)).json()).content, old.toString());
    assert.deepEqual(await (await reader.context.post(`/api/documents/${id}/versions/2/download`, { headers: reader.headers })).body(), bytes);
    documents.push({ id, currentRevision: 2, currentContentSha256: hash(preview.content), currentLocationsSha256: hash(preview.locationsJson), historicalContentSha256: hash(old), originalSha256: hash(bytes), historicalOriginalSha256: hash(old) });
    originals.push(id); passed(filename + '新修订真实解析、权限隔离、独立发布及稳定历史');
  }
  const id = originals[0];
  const current = await (await writer.context.get(`/api/documents/${id}`)).json();
  assert.equal((await writer.context.post(`/api/documents/${id}/versions`, { headers: writer.headers, multipart: { currentVersion: String(current.version), file: { name: '损坏修订.pdf', mimeType: 'application/pdf', buffer: Buffer.from('%PDF-broken') } } })).status(), 200);
  await until(async () => (await (await writer.context.get(`/api/documents/${id}/versions`)).json()).find(item => item.number === 3)?.parseState === 'FAILED', 'broken revision failure');
  let failed = (await (await writer.context.get(`/api/documents/${id}/versions`)).json()).find(item => item.number === 3);
  await mutate(writer, `/api/tasks/${failed.taskId}/retry`, { version: failed.taskVersion });
  await until(async () => { const next = (await (await writer.context.get(`/api/documents/${id}/versions`)).json()).find(item => item.number === 3); return next.parseState === 'FAILED' && next.taskVersion > failed.taskVersion; }, 'retry failed PDF');
  assert.equal(hash((await (await reader.context.get(`/api/documents/${id}`)).json()).content), documents[0].currentContentSha256);
  passed('坏PDF候选失败并重试，当前发布内容持续可用');
  const bytes = Buffer.alloc(5 * 1024 * 1024, 65);
  const upload = await (await mutate(writer, `/api/libraries/${library}/uploads`, { filename: '恢复时丢弃的临时上传.txt', byteSize: bytes.length, sha256: hash(bytes) })).json();
  const chunk = bytes.subarray(0, upload.chunkSize);
  assert.equal((await writer.context.put(`/api/uploads/${upload.id}/chunks/0`, { headers: { ...writer.headers, 'X-Chunk-SHA256': hash(chunk), 'Content-Type': 'application/octet-stream' }, data: chunk })).status(), 200);
  passed('保留未完成上传供恢复演练验证临时分片及预留空间清理');
  assert.deepEqual(errors, []); passed('修订产品界面无未处理浏览器错误');
  fs.writeFileSync(path.join(root, '.local/restore-fixture.json'), JSON.stringify({ library, writerName, readerName, password, documents, failedRevisionDocument: id, uploadId: upload.id }, null, 2));
  fs.writeFileSync(path.join(root, 'docs/evidence/revision-processing-e2e-summary.json'), JSON.stringify({ date: '2026-11-14', database: 'zhixu_security_test', passed: checks.length, failed: 0, checks, scope: 'Automated regression with real local parser' }, null, 2));
  console.log(checks.length + ' revision browser/integration checks passed.');
}
main().catch(async error => { if (page) await page.screenshot({ path: path.join(root, '.local/revision-e2e-failure.png'), fullPage: true }).catch(() => {}); console.error(String(error.message).replaceAll(config['knowledge.bootstrap.password'], '[redacted]')); process.exitCode = 1; }).finally(async () => { if (browser) await browser.close(); for (const client of clients) await client.dispose(); });
