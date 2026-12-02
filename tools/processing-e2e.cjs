const { chromium, request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs');
const path = require('path');
const assert = require('assert/strict');
const crypto = require('crypto');
const root = path.resolve(__dirname, '..');
const config = Object.fromEntries(fs.readFileSync(path.join(root, '.local/e2e.properties'), 'utf8')
  .split(/\r?\n/).filter(line => line.includes('=')).map(line => {
    const offset = line.indexOf('='); return [line.slice(0, offset), line.slice(offset + 1)];
  }));
const evidence = path.join(root, 'docs/evidence');
const fixtures = path.join(root, '.local/parser-fixtures');
const checks = [];
const clients = [];
let browser;
let page;
function passed(name) { checks.push({ name, result: 'passed' }); }
async function until(predicate, label) {
  const deadline = Date.now() + 60000;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise(resolve => setTimeout(resolve, 250));
  }
  throw new Error('Timed out waiting for ' + label);
}
async function main() {
  const client = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(client);
  let csrf = await (await client.get('/api/auth/csrf')).json();
  assert.equal((await client.post('/api/auth/login', { form: { username: 'admin', password: config['knowledge.bootstrap.password'] }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  csrf = await (await client.get('/api/auth/csrf')).json();
  const headers = { [csrf.headerName]: csrf.token };
  const direct = await request.newContext({ baseURL: 'http://127.0.0.1:8089' }); clients.push(direct);
  assert.equal((await direct.get('/health')).status(), 401);
  assert.equal((await direct.post('/parse', { data: Buffer.from('invalid'), headers: { Authorization: 'Bearer invalid', 'X-Document-Format': 'pdf' } })).status(), 401);
  assert.equal((await direct.post('/preview?page=1', { data: Buffer.from('invalid'), headers: { 'X-Document-Format': 'pdf' } })).status(), 401);
  passed('Python处理服务的健康与解析入口均校验服务凭据');
  assert.equal((await (await client.get('/api/processing/capabilities')).json()).connected, true);
  const libraryResponse = await client.post('/api/libraries', { data: { name: '文档处理验证库', description: '本轮隔离验证' }, headers });
  assert.equal(libraryResponse.status(), 200); const library = (await libraryResponse.json()).id;
  browser = await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  page = await browser.newPage({ viewport: { width: 1440, height: 960 } });
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  await page.goto('http://127.0.0.1:5174');
  await page.getByLabel('账号', { exact: true }).fill('admin');
  await page.getByLabel('密码', { exact: true }).fill(config['knowledge.bootstrap.password']);
  await page.getByRole('button', { name: /^登\s*录$/ }).click();
  await page.getByRole('button', { name: '知识库', exact: true }).click();
  await page.getByRole('button', { name: /文档处理验证库/ }).click();
  await page.locator('input[type=file]').setInputFiles(path.join(fixtures, '制度.docx'));
  await until(async () => (await (await client.get(`/api/libraries/${library}/documents`)).json()).some(item => item.title === '制度' && item.parseState === 'READY'), 'DOCX processing');
  await page.getByRole('button', { name: '制度', exact: true }).click();
  const wordFrame = page.frameLocator('iframe[title="制度.docx 预览"]');
  await wordFrame.getByText('差旅住宿上限500元，需部门审批。', { exact: true }).waitFor();
  await wordFrame.getByRole('cell', { name: '审批责任人' }).waitFor();
  await page.getByText('提取文字', { exact: true }).click();
  await page.getByText('正文段落1', { exact: true }).waitFor();
  await page.getByText('差旅住宿上限500元，需部门审批。', { exact: true }).waitFor();
  await page.getByText('源文件', { exact: true }).click();
  await wordFrame.getByRole('cell', { name: '审批责任人' }).waitFor();
  assert.equal(await page.getByRole('button', { name: '提交审核', exact: true }).count(), 1);
  await until(async () => {
    const bounds = await page.locator('.ant-drawer-content-wrapper').boundingBox();
    return bounds && Math.abs(bounds.x + bounds.width - 1440) < 1 && bounds.x < 1000;
  }, 'desktop reader animation');
  await page.locator('.ant-drawer-content-wrapper').evaluate(async element => {
    await Promise.all(element.getAnimations({ subtree: true }).map(animation => animation.finished.catch(() => {})));
  });
  await page.locator('.ant-message-notice').waitFor({ state: 'hidden' });
  await page.screenshot({ path: path.join(evidence, 'parsed-docx-desktop.png'), fullPage: true });
  await page.locator('.ant-drawer-close').click(); passed('浏览器上传DOCX，真实后台解析并展示段落及表格位置');
  const documents = {};
  for (const [filename, expected] of [['文字.pdf', 'Travel policy 500'], ['标准.xlsx', 'A1:B1=住宿500元'], ['培训.pptx', '研发知识分享流程'], ['扫描.png', '500'], ['扫描.jpg', '500'], ['扫描.pdf', '500']]) {
    const uploaded = await client.post(`/api/libraries/${library}/documents`, { multipart: { file: { name: filename, mimeType: 'application/octet-stream', buffer: fs.readFileSync(path.join(fixtures, filename)) } }, headers });
    assert.equal(uploaded.status(), 200, filename + ' upload'); const id = (await uploaded.json()).id;
    await until(async () => {
      const document = await (await client.get(`/api/documents/${id}`)).json();
      if (document.parseState === 'FAILED') throw new Error(filename + ' processing failed');
      return document.parseState === 'READY';
    }, filename);
    const document = await (await client.get(`/api/documents/${id}`)).json();
    assert.ok(document.content.includes(expected), filename + ' expected extracted text');
    assert.ok(JSON.parse(document.locationsJson).length > 0);
    assert.equal(Object.hasOwn(document, 'objectKey'), false);
    assert.deepEqual(await (await client.post(`/api/documents/${id}/download`, { headers })).body(), fs.readFileSync(path.join(fixtures, filename)));
    documents[filename] = id; passed(filename + '真实解析、位置保留和受控原字节下载');
  }
  await page.getByRole('button', { name: '处理任务', exact: true }).click();
  await page.getByRole('cell', { name: '扫描.png', exact: false }).first().waitFor();
  const pngRow = page.getByRole('row').filter({ hasText: '扫描.png' });
  await pngRow.getByRole('button', { name: '扫描', exact: true }).click();
  const image = page.getByRole('img', { name: '扫描.png', exact: true });
  await image.waitFor(); await until(() => image.evaluate(item => item.complete && item.naturalWidth > 0), 'original image');
  await page.getByText('提取文字', { exact: true }).click();
  await page.getByText(/识别置信度/).first().waitFor();
  await page.setViewportSize({ width: 390, height: 844 });
  await until(async () => {
    const bounds = await page.locator('.ant-drawer-content-wrapper').boundingBox();
    return bounds && Math.abs(bounds.x) < 1 && bounds.width <= 390 && bounds.width >= 389;
  }, 'mobile reader resize');
  await page.screenshot({ path: path.join(evidence, 'parsed-ocr-mobile.png'), fullPage: false });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.locator('.ant-drawer-close').click();
  await page.setViewportSize({ width: 1440, height: 960 }); passed('图片原件预览、OCR置信度和手机阅读适配');
  const pdfRow = page.getByRole('row').filter({ hasText: '文字.pdf' });
  await pdfRow.getByRole('button', { name: '文字', exact: true }).click();
  const pdfPreview = page.getByRole('img', { name: '文字.pdf 第1页' });
  await pdfPreview.waitFor();
  assert.ok((await pdfPreview.getAttribute('src')).startsWith('data:image/png;base64,'));
  await page.locator('.ant-drawer-close').click(); passed('PDF受控原件预览入口');
  const xlsxRow = page.getByRole('row').filter({ hasText: '标准.xlsx' });
  await xlsxRow.getByRole('button', { name: '标准', exact: true }).click();
  const sheetFrame = page.frameLocator('iframe[title="标准.xlsx 预览"]');
  await sheetFrame.getByRole('cell', { name: '住宿500元' }).waitFor();
  assert.equal(await sheetFrame.getByText('隐藏行内容').count(), 0);
  assert.equal(await sheetFrame.getByText('保密隐藏内容').count(), 0);
  await page.locator('.ant-drawer-close').click();
  const pptRow = page.getByRole('row').filter({ hasText: '培训.pptx' });
  await pptRow.getByRole('button', { name: '培训', exact: true }).click();
  await page.frameLocator('iframe[title="培训.pptx 预览"]').getByText('研发知识分享流程', { exact: true }).waitFor();
  await page.locator('.ant-drawer-close').click(); passed('XLSX网格及PPTX幻灯片默认从原件生成，Excel隐藏内容未渲染');

  const password = 'Qa1!' + crypto.randomBytes(24).toString('base64url');
  async function member(username, role) {
    assert.equal((await client.post('/api/admin/users', { headers, data: { username, displayName: username, password } })).status(), 200);
    const users = await (await client.get('/api/admin/users')).json();
    const userId = users.find(user => user.username === username).id;
    assert.equal((await client.put(`/api/libraries/${library}/members`, { headers, data: { userId, role, canDownload: false } })).status(), 200);
    const session = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(session);
    let token = await (await session.get('/api/auth/csrf')).json();
    assert.equal((await session.post('/api/auth/login', { form: { username, password }, headers: { [token.headerName]: token.token } })).status(), 200);
    token = await (await session.get('/api/auth/csrf')).json();
    return { session, headers: { [token.headerName]: token.token }, userId };
  }
  async function upload(name, buffer) {
    const response = await client.post(`/api/libraries/${library}/documents`, { headers, multipart: { file: { name, mimeType: 'application/octet-stream', buffer } } });
    assert.equal(response.status(), 200);
    return (await response.json()).id;
  }
  const reviewer = await member('qa_source_reviewer', 'REVIEWER');
  const reader = await member('qa_source_reader', 'READER');
  const photo = fs.readFileSync(path.join(fixtures, '无字照片.png'));
  const photoId = await upload('园区实景参考.png', photo);
  const documentUrl = `/api/documents/${photoId}`;
  const previewUrl = documentUrl + '/preview?revision=1';
  await until(async () => (await (await client.get(documentUrl)).json()).parseState === 'READY', 'valid photo without OCR text');
  let photoDocument = await (await client.get(documentUrl)).json();
  assert.equal(photoDocument.content, '');
  assert.equal((await reader.session.post(previewUrl, { headers: reader.headers })).status(), 404);
  assert.equal((await client.post(documentUrl + '/transition', { headers, data: { version: photoDocument.version, action: 'submit' } })).status(), 200);
  photoDocument = await (await client.get(documentUrl)).json();
  assert.equal((await reviewer.session.post(documentUrl + '/transition', { headers: reviewer.headers, data: { version: photoDocument.version, action: 'approve' } })).status(), 200);
  const titleMatches = await (await reader.session.get('/api/search/fulltext?mode=exact&q=' + encodeURIComponent('园区实景参考'))).json();
  assert.deepEqual(titleMatches.items.map(item => item.id), [photoId]);
  assert.equal(titleMatches.items[0].bodyMatch, false);
  passed('无文字图片保留空正文，经独立审核发布后按标题可搜索');
  const previewResponse = await reader.session.post(previewUrl, { headers: reader.headers });
  assert.equal(previewResponse.status(), 200);
  assert.equal(previewResponse.headers()['cache-control'], 'no-store');
  const preview = await previewResponse.json();
  assert.notDeepEqual(Buffer.from(preview.image, 'base64'), photo);
  assert.equal((await reader.session.post(documentUrl + '/download', { headers: reader.headers })).status(), 403);
  assert.equal((await reader.session.post(documentUrl + '/preview?revision=2', { headers: reader.headers })).status(), 409);
  const readerPage = await browser.newPage();
  await readerPage.goto('http://127.0.0.1:5174');
  await readerPage.getByLabel('账号', { exact: true }).fill('qa_source_reader');
  await readerPage.getByLabel('密码', { exact: true }).fill(password);
  await readerPage.getByRole('button', { name: /^登\s*录$/ }).click();
  await readerPage.getByRole('button', { name: '搜索资料', exact: true }).click();
  await readerPage.getByPlaceholder('输入文档标题或正文关键词').fill('园区实景参考');
  await readerPage.getByRole('button', { name: /^搜\s*索$/ }).click();
  await readerPage.getByRole('button', { name: '园区实景参考', exact: true }).click();
  await readerPage.getByRole('img', { name: '园区实景参考.png', exact: true }).waitFor();
  assert.equal(await readerPage.getByRole('button', { name: '下载原文件', exact: true }).isDisabled(), true);
  await readerPage.setViewportSize({ width: 390, height: 844 });
  await until(async () => {
    const bounds = await readerPage.locator('.ant-drawer-content-wrapper').boundingBox();
    return bounds && Math.abs(bounds.x) < 1 && bounds.width <= 390;
  }, 'source viewer mobile layout');
  await readerPage.getByRole('img', { name: '园区实景参考.png', exact: true }).scrollIntoViewIfNeeded();
  assert.ok(await readerPage.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await readerPage.screenshot({ path: path.join(evidence, 'source-viewer-mobile.png'), fullPage: false });
  assert.equal((await client.delete(`/api/libraries/${library}/members/${reader.userId}`, { headers })).status(), 200);
  assert.equal((await reader.session.post(previewUrl, { headers: reader.headers })).status(), 404);
  await readerPage.getByRole('img', { name: '园区实景参考.png', exact: true }).waitFor({ state: 'hidden' });
  await readerPage.close();
  passed('只读成员默认看原图，不能下载，撤权后旧预览入口和页面均关闭');

  const markdown = '# 源文件排版\n\n| 部门 | 角色 |\n| --- | --- |\n| 研发 | 阅读者 |\n\n<script>invalid()</script>\n';
  await upload('排版验证.md', Buffer.from(markdown));
  await page.getByRole('button', { name: '知识库', exact: true }).click();
  await page.getByRole('button', { name: '返回全部知识库', exact: true }).click();
  await page.getByRole('button', { name: /文档处理验证库/ }).click();
  await page.getByRole('button', { name: '排版验证', exact: true }).click();
  await page.getByRole('heading', { name: '源文件排版', exact: true }).waitFor();
  await page.getByRole('cell', { name: '研发', exact: true }).waitFor();
  await page.screenshot({ path: path.join(evidence, 'source-markdown-desktop.png'), fullPage: true });
  await page.getByText('Markdown 源码', { exact: true }).click();
  assert.equal(await page.locator('.source-text').textContent(), markdown);
  await page.locator('.ant-drawer-close').click();
  await page.getByRole('button', { name: '处理任务', exact: true }).click();
  passed('Markdown 默认排版阅读，可切换查看未执行的源文件文本');
  const broken = await client.post(`/api/libraries/${library}/documents`, { multipart: { file: { name: '损坏文件.pdf', mimeType: 'application/pdf', buffer: Buffer.from('%PDF-broken') } }, headers });
  assert.equal(broken.status(), 200); const brokenId = (await broken.json()).id;
  await until(async () => (await (await client.get(`/api/documents/${brokenId}`)).json()).parseState === 'FAILED', 'failed PDF');
  const brokenRow = page.getByRole('row').filter({ hasText: '损坏文件.pdf' });
  await brokenRow.getByRole('button', { name: '重新处理', exact: true }).click();
  await until(async () => {
    const tasks = await (await client.get('/api/tasks')).json();
    return tasks.find(item => item.documentId === brokenId).version >= 4;
  }, 'retried task'); passed('损坏PDF显示失败原因，界面重新处理可持久化');
  const empty = await client.post(`/api/libraries/${library}/documents`, { multipart: { file: { name: '取消验证.pdf', mimeType: 'application/pdf', buffer: Buffer.from('%PDF-cancel') } }, headers });
  const emptyId = (await empty.json()).id;
  const task = (await (await client.get('/api/tasks')).json()).find(item => item.documentId === emptyId);
  assert.equal((await client.post(`/api/tasks/${task.id}/cancel`, { data: { version: task.version }, headers })).status(), 200);
  await until(async () => (await (await client.get(`/api/documents/${emptyId}`)).json()).parseState === 'CANCELLED', 'cancelled task');
  passed('取消任务后文档状态同步');
  await until(async () => (await (await client.get(`/api/documents/${brokenId}`)).json()).parseState === 'FAILED', 'retried failure');
  await page.getByRole('row').filter({ hasText: '取消验证.pdf' }).getByText('已取消', { exact: true }).waitFor();
  await page.locator('.ant-message-notice').waitFor({ state: 'hidden' });
  await page.evaluate(() => window.scrollTo(0, 0));
  await page.screenshot({ path: path.join(evidence, 'processing-tasks-desktop.png'), fullPage: true });
  assert.deepEqual(errors, []); passed('文档处理界面无未处理浏览器错误');
  fs.writeFileSync(path.join(evidence, 'processing-e2e-summary.json'), JSON.stringify({ date: new Date().toISOString().slice(0, 10), recordedAt: new Date().toISOString(), database: 'zhixu_security_test', parser: 'local Python + RapidOCR', passed: checks.length, failed: 0, checks, limitation: 'Automated regression only. Full acceptance cases remain unexecuted.' }, null, 2));
  console.log(checks.length + ' document processing browser/integration checks passed.');
}
main().catch(async error => {
  if (page) await page.screenshot({ path: path.join(root, '.local/processing-e2e-failure.png'), fullPage: true }).catch(() => {});
  console.error(String(error.stack || error.message).replaceAll(config['knowledge.bootstrap.password'], '[redacted]')); process.exitCode = 1;
}).finally(async () => { if (browser) await browser.close(); for (const client of clients) await client.dispose(); });
