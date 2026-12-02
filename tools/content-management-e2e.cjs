const { chromium, request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const config = Object.fromEntries(fs.readFileSync(path.join(root, '.local/e2e.properties'), 'utf8').split(/\r?\n/)
  .filter(line => line.includes('=')).map(line => { const offset = line.indexOf('='); return [line.slice(0, offset), line.slice(offset + 1)]; }));
const password = 'Qa1!' + crypto.randomBytes(24).toString('base64url');
const evidence = path.join(root, 'docs/evidence');
const clients = [];
const checks = [];
let browser;
let page;
function passed(name) { checks.push({ name, result: 'passed' }); }
async function until(predicate, label) {
  const deadline = Date.now() + 60000;
  while (Date.now() < deadline) { if (await predicate()) return; await new Promise(resolve => setTimeout(resolve, 200)); }
  throw new Error('Timed out waiting for ' + label);
}
async function client(username, secret) {
  const context = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(context);
  let csrf = await (await context.get('/api/auth/csrf')).json();
  assert.equal((await context.post('/api/auth/login', { form: { username, password: secret }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  csrf = await (await context.get('/api/auth/csrf')).json();
  return { context, headers: { [csrf.headerName]: csrf.token } };
}
async function mutate(actor, method, url, data) { return actor.context[method](url, { headers: actor.headers, data }); }
async function login(page, username, secret) {
  await page.goto('http://127.0.0.1:5174');
  await page.getByLabel('账号', { exact: true }).fill(username);
  await page.getByLabel('密码', { exact: true }).fill(secret);
  await page.getByRole('button', { name: /^登\s*录$/ }).click();
  await page.getByRole('heading', { name: /^你好，/ }).waitFor();
}
async function openLibrary(page) {
  await page.getByRole('button', { name: '知识库', exact: true }).click();
  await page.getByRole('button', { name: /资料治理验证库/ }).first().click();
  await page.getByRole('heading', { name: '资料治理验证库', exact: true }).waitFor();
}
async function settleDrawer(page) {
  await page.locator('.ant-drawer-content-wrapper').evaluate(async element => {
    await Promise.all(element.getAnimations({ subtree: true }).map(animation => animation.finished.catch(() => {})));
  });
}
async function main() {
  const admin = await client('admin', config['knowledge.bootstrap.password']);
  const suffix = Date.now().toString(36);
  const writerName = 'qa_writer_' + suffix;
  const readerName = 'qa_reader_' + suffix;
  for (const [username, displayName] of [[writerName, '修订编辑'], [readerName, '授权读者']]) {
    assert.equal((await mutate(admin, 'post', '/api/admin/users', { username, displayName, password })).status(), 200);
  }
  const users = await (await admin.context.get('/api/admin/users')).json();
  const writerId = users.find(user => user.username === writerName).id;
  const readerId = users.find(user => user.username === readerName).id;
  const writer = await client(writerName, password);
  const reader = await client(readerName, password);
  const library = (await (await mutate(admin, 'post', '/api/libraries', { name: '资料治理验证库', description: '目录、续传和版本隔离验证' })).json()).id;
  for (const [userId, role] of [[writerId, 'REVIEWER'], [readerId, 'READER']]) {
    assert.equal((await mutate(admin, 'put', `/api/libraries/${library}/members`, { userId, role, canDownload: true })).status(), 200);
  }
  browser = await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await login(page, 'admin', config['knowledge.bootstrap.password']);
  await openLibrary(page);
  let releaseSecond;
  let secondSeen;
  const secondReached = new Promise(resolve => { secondSeen = resolve; });
  const gate = new Promise(resolve => { releaseSecond = resolve; });
  let firstChunkRequests = 0;
  page.on('request', request => { if (/\/chunks\/0$/.test(request.url())) firstChunkRequests++; });
  await page.route('**/api/uploads/*/chunks/1', async route => { secondSeen(); await gate; await route.continue().catch(() => {}); });
  const large = { name: '分片续传.txt', mimeType: 'text/plain', buffer: Buffer.alloc(5 * 1024 * 1024, 65) };
  await page.locator('input[type=file]').setInputFiles(large);
  await Promise.race([secondReached, new Promise((_, reject) => setTimeout(() => reject(new Error('Second chunk was not requested')), 30000))]);
  await page.getByRole('button', { name: /^暂\s*停$/ }).click();
  releaseSecond();
  await page.getByText('已暂停', { exact: true }).waitFor();
  const partial = (await (await admin.context.get(`/api/libraries/${library}/uploads`)).json())[0];
  assert.deepEqual(partial.received, [0]);
  await page.reload();
  await openLibrary(page);
  await page.getByText('可恢复的上传', { exact: true }).waitFor();
  await page.getByRole('listitem').filter({ hasText: '分片续传.txt' }).locator('input[type=file]').setInputFiles(large);
  await until(async () => {
    const response = await admin.context.get(`/api/uploads/${partial.id}`);
    return (await response.json()).state === 'COMPLETED';
  }, 'resumed upload completion');
  assert.equal(firstChunkRequests, 1);
  await page.unroute('**/api/uploads/*/chunks/1');
  passed('5MiB文件暂停、刷新后重选续传，服务端已接收分片保持一次上传');
  const completed = await (await admin.context.get(`/api/uploads/${partial.id}`)).json();
  assert.equal((await mutate(admin, 'post', `/api/uploads/${partial.id}/complete`)).status(), 200);
  assert.equal((await (await mutate(admin, 'post', `/api/uploads/${partial.id}/complete`)).json()).id, completed.documentId);
  passed('重复合并请求返回同一文档标识');
  assert.deepEqual(await (await admin.context.post(`/api/documents/${completed.documentId}/download`, { headers: admin.headers })).body(), large.buffer);
  assert.equal((await (await admin.context.get(`/api/documents/${completed.documentId}`)).json()).content.length, large.buffer.length);
  passed('5MiB文本完整读取和原字节下载，兼容4MiB数据库单次数据限制');
  await page.getByRole('button', { name: '管理目录与标签', exact: true }).click();
  const manager = page.getByRole('dialog', { name: '目录与标签', exact: true });
  await manager.getByLabel('目录名称', { exact: true }).fill('企业制度');
  await manager.getByRole('button', { name: '创建目录', exact: true }).click();
  await manager.getByRole('listitem').filter({ hasText: '企业制度' }).waitFor();
  await manager.locator('.ant-btn-loading').waitFor({ state: 'hidden' });
  await manager.getByRole('button', { name: '新建标签', exact: true }).click();
  await manager.getByLabel('标签名称', { exact: true }).fill('财务');
  await manager.getByRole('button', { name: '创建标签', exact: true }).click();
  await manager.getByText('财务', { exact: true }).waitFor();
  await manager.getByRole('button', { name: 'Close', exact: true }).click();
  passed('通过界面创建目录和标签并持久化');
  const uploaded = await writer.context.post(`/api/libraries/${library}/documents`, { multipart: { file: { name: '费用标准.txt', mimeType: 'text/plain', buffer: Buffer.from('住宿标准500元') } }, headers: writer.headers });
  assert.equal(uploaded.status(), 200); const document = (await uploaded.json()).id;
  assert.equal((await mutate(writer, 'post', `/api/documents/${document}/transition`, { version: 0, action: 'submit' })).status(), 200);
  assert.equal((await mutate(admin, 'post', `/api/documents/${document}/transition`, { version: 1, action: 'approve' })).status(), 200);
  await page.reload(); await openLibrary(page);
  await page.getByRole('button', { name: '费用标准', exact: true }).click();
  await page.getByRole('button', { name: '整理目录与标签', exact: true }).click();
  const organize = page.getByRole('dialog', { name: '整理资料', exact: true });
  await organize.getByLabel('所属目录', { exact: true }).click();
  await page.locator('.ant-select-item-option').filter({ hasText: '企业制度' }).click();
  await organize.getByLabel('资料标签', { exact: true }).click();
  await page.locator('.ant-select-item-option').filter({ hasText: '财务' }).click();
  await organize.getByText('整理资料', { exact: true }).click();
  await organize.getByRole('button', { name: '保存整理', exact: true }).click();
  await organize.waitFor({ state: 'hidden' });
  await page.locator('.ant-drawer-close').click();
  await page.getByRole('combobox', { name: '筛选目录', exact: true }).click();
  await page.locator('.ant-select-item-option').filter({ hasText: '企业制度' }).click();
  await until(async () => await page.getByRole('button', { name: '费用标准', exact: true }).count() === 1
    && await page.getByRole('button', { name: '分片续传', exact: true }).count() === 0, 'directory filter refresh');
  await page.screenshot({ path: path.join(evidence, 'classified-library-desktop.png'), fullPage: true });
  passed('文档归类后可按目录筛选，原文档标识保持稳定');
  const writerPage = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  writerPage.on('pageerror', error => errors.push(error.message));
  await login(writerPage, writerName, password); await openLibrary(writerPage);
  await writerPage.getByRole('button', { name: '费用标准', exact: true }).click();
  await writerPage.getByRole('button', { name: '内容版本', exact: true }).click();
  const writerVersions = writerPage.getByRole('dialog', { name: '内容版本', exact: true });
  await writerVersions.getByLabel('修订说明', { exact: true }).fill('提高住宿标准');
  await writerVersions.locator('input[type=file]').setInputFiles({ name: '标准修订.txt', mimeType: 'text/plain', buffer: Buffer.from('住宿标准600元') });
  await writerVersions.getByRole('button', { name: '修订送审', exact: true }).waitFor();
  await until(async () => await writerVersions.locator('button.ant-btn-loading').count() === 0, 'revision upload settled');
  await writerVersions.getByRole('button', { name: '修订送审', exact: true }).click();
  await writerVersions.getByText('待审核', { exact: true }).waitFor();
  assert.equal((await (await reader.context.get(`/api/documents/${document}`)).json()).content, '住宿标准500元');
  assert.equal((await (await reader.context.get(`/api/documents/${document}/versions`)).json()).length, 1);
  passed('新修订送审期间旧发布版本保持可读，读者无法读取候选草稿');
  await page.getByRole('button', { name: '费用标准', exact: true }).click();
  await page.getByRole('button', { name: '内容版本', exact: true }).click();
  const versions = page.getByRole('dialog', { name: '内容版本', exact: true });
  await versions.getByRole('button', { name: '批准修订', exact: true }).click();
  await until(async () => (await (await reader.context.get(`/api/documents/${document}`)).json()).content === '住宿标准600元', 'approved revision');
  await until(async () => await versions.locator('button.ant-btn-loading').count() === 0, 'approval settled');
  const [historicalFile] = await Promise.all([
    page.waitForEvent('download'),
    versions.getByRole('row').filter({ hasText: 'V1' }).getByRole('button', { name: '下载此版本', exact: true }).click(),
  ]);
  assert.equal(fs.readFileSync(await historicalFile.path(), 'utf8'), '住宿标准500元');
  passed('通过界面下载历史版本原件，内容保持对应版本');
  await versions.getByRole('button', { name: 'V1', exact: true }).click();
  const history = page.getByRole('dialog', { name: '历史版本内容', exact: true });
  await history.getByText('住宿标准500元', { exact: true }).waitFor();
  await history.getByRole('button', { name: 'Close', exact: true }).click();
  passed('独立审核后切换当前内容，历史V1仍返回原始500元内容');
  await versions.getByRole('combobox', { name: '对照版本', exact: true }).click();
  await page.locator('.ant-select-item-option').filter({ hasText: 'V1 · 已发布' }).click();
  await page.locator('.ant-select-item-option').filter({ hasText: 'V2 · 已发布' }).click();
  await versions.locator('.ant-modal-title').click();
  await versions.getByRole('button', { name: '对照查看', exact: true }).click();
  const comparison = page.getByRole('dialog', { name: '版本内容对照', exact: true });
  await comparison.getByText('住宿标准500元', { exact: true }).waitFor();
  await comparison.getByText('住宿标准600元', { exact: true }).waitFor();
  await page.setViewportSize({ width: 390, height: 844 });
  await comparison.evaluate(async element => { await Promise.all(element.getAnimations({ subtree: true }).map(animation => animation.finished.catch(() => {}))); });
  await until(async () => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'mobile comparison layout after viewport resize');
  await page.screenshot({ path: path.join(evidence, 'revision-comparison-mobile.png'), fullPage: false });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await comparison.getByRole('button', { name: 'Close', exact: true }).click();
  await page.setViewportSize({ width: 1440, height: 1000 });
  passed('两个历史版本可并排对照，手机宽度无页面横向溢出');
  await versions.getByRole('row').filter({ hasText: 'V1' }).getByRole('button', { name: '恢复为草稿', exact: true }).click();
  await page.locator('.ant-popover:visible').getByRole('button', { name: /^确\s*[定认]$/ }).click();
  await versions.getByRole('button', { name: '修订送审', exact: true }).click();
  assert.equal((await (await reader.context.get(`/api/documents/${document}`)).json()).content, '住宿标准600元');
  await writerVersions.getByRole('button', { name: 'Close', exact: true }).click();
  await writerPage.getByRole('button', { name: '内容版本', exact: true }).click();
  await writerVersions.getByRole('button', { name: '批准修订', exact: true }).click();
  await until(async () => (await (await reader.context.get(`/api/documents/${document}`)).json()).content === '住宿标准500元', 'restored revision');
  assert.equal((await (await reader.context.get(`/api/documents/${document}/versions/2`)).json()).content, '住宿标准600元');
  passed('恢复历史内容形成新草稿，经另一人审核后发布，V2引用继续稳定');
  await writerVersions.getByRole('button', { name: 'Close', exact: true }).click();
  await writerPage.close();
  await versions.getByRole('button', { name: 'Close', exact: true }).click();
  await page.locator('.ant-drawer-close').click();
  const abandoned = await (await mutate(admin, 'post', `/api/libraries/${library}/uploads`, { filename: '待取消.txt', byteSize: 1, sha256: crypto.createHash('sha256').update('B').digest('hex') })).json();
  await page.reload(); await openLibrary(page);
  await page.getByRole('listitem').filter({ hasText: '待取消.txt' }).getByRole('button', { name: '取消上传', exact: true }).click();
  await until(async () => (await (await admin.context.get(`/api/uploads/${abandoned.id}`)).json()).state === 'CANCELLED', 'cancelled upload');
  const currentLibrary = (await (await admin.context.get('/api/libraries')).json()).find(item => item.id === library);
  assert.equal(currentLibrary.reservedBytes, 0);
  passed('通过界面取消未完成上传并释放预留容量');
  await page.locator('input[type=file]').first().setInputFiles([
    { name: '批量一.txt', mimeType: 'text/plain', buffer: Buffer.from('批量导入一') },
    { name: '批量二.md', mimeType: 'text/markdown', buffer: Buffer.from('批量导入二') },
  ]);
  await until(async () => {
    const documents = await (await admin.context.get(`/api/libraries/${library}/documents`)).json();
    return ['批量一.txt', '批量二.md'].every(filename => documents.some(document => document.filename === filename && document.parseState === 'READY'));
  }, 'batch upload');
  passed('界面一次多选两份资料，顺序上传并分别持久化');
  const current = await (await admin.context.get(`/api/documents/${document}`)).json();
  const adminId = users.find(user => user.username === 'admin').id;
  assert.equal((await mutate(admin, 'put', `/api/documents/${document}/access`, { restricted: true, userIds: [adminId, writerId], version: current.version })).status(), 200);
  assert.equal((await reader.context.get(`/api/documents/${document}/versions`)).status(), 404);
  assert.equal((await reader.context.post(`/api/documents/${document}/versions/1/download`, { headers: reader.headers })).status(), 404);
  passed('收紧文档白名单后历史列表与历史原件入口即时受控');
  assert.deepEqual(errors, []); passed('本轮界面无未处理浏览器异常');
  fs.writeFileSync(path.join(evidence, 'content-management-browser-checks.json'), JSON.stringify({ date: '2026-11-14', database: 'zhixu_security_test', passed: checks.length, failed: 0, checks, limitation: 'Development regression only. Full acceptance cases remain unexecuted.' }, null, 2));
  console.log(checks.length + ' content management checks passed.');
}
main().catch(async error => {
  if (page) fs.writeFileSync(path.join(root, '.local/content-management-accessibility.txt'), await page.locator('body').ariaSnapshot().catch(() => 'unavailable'));
  if (page) fs.writeFileSync(path.join(root, '.local/content-management-overflow.json'), JSON.stringify(await page.evaluate(() => [...document.querySelectorAll('body *')].filter(element => { const box = element.getBoundingClientRect(); return box.width > 0 && box.right > innerWidth + 1; }).map(element => ({ tag: element.tagName, class: element.className, width: element.getBoundingClientRect().width, right: element.getBoundingClientRect().right, display: getComputedStyle(element).display }))).catch(() => []), null, 2));
  if (page) await page.screenshot({ path: path.join(root, '.local/content-management-failure.png'), fullPage: true }).catch(() => {});
  console.error(String(error.message).replaceAll(password, '[redacted]').replaceAll(config['knowledge.bootstrap.password'], '[redacted]'));
  process.exitCode = 1;
}).finally(async () => { if (browser) await browser.close(); for (const context of clients) await context.dispose(); });
