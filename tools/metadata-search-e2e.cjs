const { chromium, request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), crypto = require('crypto'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const config = Object.fromEntries(fs.readFileSync(path.join(root, '.local/e2e.properties'), 'utf8').split(/\r?\n/).filter(line => line.includes('=')).map(line => { const n = line.indexOf('='); return [line.slice(0, n), line.slice(n + 1)]; }));
const database = new URL(config['spring.datasource.url'].replace(/^jdbc:/, ''));
assert.equal(database.hostname, '127.0.0.1'); assert.equal(database.pathname, '/zhixu_security_test');
const password = 'Qa1!' + crypto.randomBytes(24).toString('base64url');
const checks = [], clients = [];
let browser, page;
const passed = name => checks.push({ name, result: 'passed' });
async function until(predicate, label) { const deadline = Date.now() + 15000; while (Date.now() < deadline) { if (await predicate()) return; await new Promise(resolve => setTimeout(resolve, 120)); } throw new Error('Timed out waiting for ' + label); }
async function login(username, secret) {
  const context = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(context);
  let csrf = await (await context.get('/api/auth/csrf')).json();
  assert.equal((await context.post('/api/auth/login', { form: { username, password: secret }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  csrf = await (await context.get('/api/auth/csrf')).json(); return { context, headers: { [csrf.headerName]: csrf.token } };
}
async function change(actor, method, url, data) { const response = await actor.context[method](url, { headers: actor.headers, data }); assert.ok(response.ok(), `${method} ${url}: ${response.status()}`); return response; }
async function get(actor, url) { const response = await actor.context.get(url); assert.equal(response.status(), 200, url); return response.json(); }
async function main() {
  const owner = await login('admin', config['knowledge.bootstrap.password']);
  for (const [username, displayName] of [['qa_writer_metadata', '资料编辑'], ['qa_reader_metadata', '资料读者']]) await change(owner, 'post', '/api/admin/users', { username, displayName, password });
  const users = await get(owner, '/api/admin/users'), writerId = users.find(user => user.username === 'qa_writer_metadata').id, readerId = users.find(user => user.username === 'qa_reader_metadata').id, ownerId = users.find(user => user.username === 'admin').id;
  const writer = await login('qa_writer_metadata', password), reader = await login('qa_reader_metadata', password);
  const library = (await (await change(owner, 'post', '/api/libraries', { name: '制度有效期验证库', description: '元数据与检索规则' })).json()).id;
  const foreign = (await (await change(owner, 'post', '/api/libraries', { name: '替代关系隔离库', description: '跨库验证' })).json()).id;
  await change(owner, 'put', `/api/libraries/${library}/members`, { userId: writerId, role: 'REVIEWER', canDownload: true });
  await change(owner, 'put', `/api/libraries/${library}/members`, { userId: readerId, role: 'READER', canDownload: true });
  async function upload(actor, libraryId, title, extension = 'txt') {
    const response = await actor.context.post(`/api/libraries/${libraryId}/documents`, { headers: actor.headers, multipart: { file: { name: title + '.' + extension, mimeType: 'text/plain', buffer: Buffer.from('制度验证正文：' + title) } } });
    assert.equal(response.status(), 200); const id = (await response.json()).id;
    // Author cannot approve their own document. Owner-created fixtures use a reviewer.
    await change(actor, 'post', `/api/documents/${id}/transition`, { version: 0, action: 'submit' });
    await change(actor === owner ? writer : owner, 'post', `/api/documents/${id}/transition`, { version: 1, action: 'approve' });
    return id;
  }
  const active = await upload(writer, library, '制度验证当前资料');
  const markdown = await upload(writer, library, '制度验证Markdown', 'md');
  const owned = await upload(owner, library, '制度验证负责人资料');
  const future = await upload(writer, library, '制度验证未来资料');
  const expired = await upload(writer, library, '制度验证过期资料');
  const old = await upload(writer, library, '制度验证旧资料');
  const replacement = await upload(writer, library, '制度验证替代资料');
  const aclOld = await upload(writer, library, '制度验证受限替代来源');
  const aclTarget = await upload(writer, library, '制度验证保密目标');
  const before = await get(writer, `/api/documents/${active}`), first = await get(writer, `/api/documents/${active}/metadata`);
  assert.equal(first.canEdit, true); assert.equal(first.canManageValidity, false);
  const view = await get(reader, `/api/documents/${active}/metadata`); assert.equal(view.canEdit, false); assert.equal(view.canManageValidity, false);
  passed('元数据按当前文档权限提供，读者只读、负责人独立管理有效期');
  await change(writer, 'put', `/api/documents/${active}/metadata`, { title: '制度验证更新标题', source: '<script>window.__metadataXss=true</script>企业制度汇编', attribution: '制度编写组', version: first.version });
  const after = await get(writer, `/api/documents/${active}`);
  assert.equal(after.sha256, before.sha256); assert.equal(after.content, before.content); assert.equal(after.byteSize, before.byteSize); assert.equal(after.authorId, writerId);
  assert.equal((await writer.context.put(`/api/documents/${active}/metadata`, { headers: writer.headers, data: { title: '旧请求覆盖', source: '', attribution: '', version: first.version } })).status(), 409);
  passed('标题来源署名可编辑，原正文哈希及上传账号不变，旧版本请求返回冲突');
  async function validity(id, data) { const current = await get(owner, `/api/documents/${id}/metadata`); return change(owner, 'put', `/api/documents/${id}/validity`, { effectiveFrom: null, expiresAt: null, replacementDocumentId: null, ...data, version: current.version }); }
  const writerValidity = await get(writer, `/api/documents/${active}/metadata`);
  assert.equal((await writer.context.put(`/api/documents/${active}/validity`, { headers: writer.headers, data: { effectiveFrom: null, expiresAt: null, replacementDocumentId: null, version: writerValidity.version } })).status(), 403);
  const invalid = await get(owner, `/api/documents/${active}/metadata`);
  assert.equal((await owner.context.put(`/api/documents/${active}/validity`, { headers: owner.headers, data: { effectiveFrom: '2099-01-01T00:00:00Z', expiresAt: '2099-01-01T00:00:00Z', replacementDocumentId: null, version: invalid.version } })).status(), 400);
  await validity(future, { effectiveFrom: '2099-01-01T00:00:00Z' });
  await validity(expired, { expiresAt: '2000-01-01T00:00:00Z' });
  await validity(old, { replacementDocumentId: replacement });
  passed('非负责人不能改变有效期，空窗口拒绝，未来和过期规则可持久保存');
  const allParams = new URLSearchParams({ q: '制度验证', libraryId: String(library), pageSize: '50' });
  const normal = await get(reader, '/api/search/fulltext?' + allParams);
  assert.ok(normal.items.some(item => item.id === active));
  assert.ok(normal.items.every(item => ![future, expired, old].includes(item.id)));
  const history = await get(reader, '/api/search/fulltext?' + allParams + '&includeInactive=true');
  assert.equal(history.total, 9);
  for (const [id, state] of [[future, 'NOT_YET_EFFECTIVE'], [expired, 'EXPIRED'], [old, 'SUPERSEDED']]) assert.equal(history.items.find(item => item.id === id).validityState, state);
  assert.equal((await reader.context.get(`/api/documents/${expired}`)).status(), 200);
  passed('默认搜索排除未生效过期及被替代资料，主动历史范围仍严格授权且标记状态');
  const cycleVersion = await get(owner, `/api/documents/${replacement}/metadata`);
  assert.ok([400, 409].includes((await owner.context.put(`/api/documents/${replacement}/validity`, { headers: owner.headers, data: { effectiveFrom: null, expiresAt: null, replacementDocumentId: old, version: cycleVersion.version } })).status()));
  // Point to a real foreign library document without exposing any details through the source.
  await change(owner, 'put', `/api/libraries/${foreign}/members`, { userId: writerId, role: 'REVIEWER', canDownload: true });
  const foreignDocument = await upload(writer, foreign, '隔离替代资料');
  assert.ok([400, 404].includes((await owner.context.put(`/api/documents/${replacement}/validity`, { headers: owner.headers, data: { effectiveFrom: null, expiresAt: null, replacementDocumentId: foreignDocument, version: cycleVersion.version } })).status()));
  await validity(aclOld, { replacementDocumentId: aclTarget });
  const targetVersion = await get(owner, `/api/documents/${aclTarget}`);
  await change(owner, 'put', `/api/documents/${aclTarget}/access`, { restricted: true, userIds: [ownerId, writerId], version: targetVersion.version });
  const masked = await get(reader, `/api/documents/${aclOld}/metadata`);
  assert.equal(masked.replacementRestricted, true); assert.equal(masked.replacementDocumentId, null); assert.equal(masked.replacementTitle, null);
  passed('替代关系拒绝循环和跨库，目标撤权后不返回目标ID或标题');
  const mdResults = await get(reader, '/api/search/fulltext?' + allParams + '&fileType=md'); assert.deepEqual(mdResults.items.map(item => item.id), [markdown]);
  const ownResults = await get(reader, '/api/search/fulltext?' + allParams + '&authorId=' + ownerId); assert.deepEqual(ownResults.items.map(item => item.id), [owned]);
  const sorted = await get(reader, '/api/search/fulltext?' + allParams + '&sort=updated-desc');
  for (let i = 1; i < sorted.items.length; i++) assert.ok(new Date(sorted.items[i - 1].updatedAt) >= new Date(sorted.items[i].updatedAt));
  const lower = await get(reader, '/api/search/fulltext?' + allParams + '&includeInactive=true&updatedFrom=2099-01-01T00%3A00%3A00Z'); assert.equal(lower.total, 0);
  passed('文件类型上传人更新时间及排序在后端组合生效');
  browser = await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  await page.goto('http://127.0.0.1:5174'); await page.getByLabel('账号', { exact: true }).fill('qa_writer_metadata'); await page.getByLabel('密码', { exact: true }).fill(password); await page.getByRole('button', { name: /^登\s*录$/ }).click();
  await page.getByRole('button', { name: '搜索资料', exact: true }).click();
  const input = page.getByPlaceholder('输入文档标题或正文关键词');
  await input.fill('制度验证更新标题'); await page.getByRole('button', { name: /^搜\s*索$/ }).click(); await page.getByRole('button', { name: '制度验证更新标题', exact: true }).click();
  await page.getByRole('button', { name: '编辑资料信息', exact: true }).waitFor();
  assert.equal(await page.getByRole('button', { name: '管理有效期', exact: true }).count(), 0);
  assert.equal(await page.evaluate(() => window.__metadataXss), undefined);
  await page.getByRole('button', { name: '编辑资料信息', exact: true }).click();
  const modal = page.getByRole('dialog', { name: '编辑资料信息', exact: true });
  await modal.getByLabel('署名作者', { exact: true }).fill('产品界面维护组');
  await modal.getByRole('button', { name: /^保\s*存$/ }).click(); await modal.waitFor({ state: 'hidden' });
  await page.getByText('产品界面维护组', { exact: true }).waitFor();
  await page.screenshot({ path: path.join(root, 'docs/evidence/document-metadata-desktop.png'), fullPage: false });
  passed('编辑者可在阅读界面保存署名，来源HTML按文字显示且无负责人入口');
  await page.locator('.ant-drawer-close').click();
  const writerPage = page;
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  page.on('pageerror', error => errors.push(error.message));
  await page.goto('http://127.0.0.1:5174'); await page.getByLabel('账号', { exact: true }).fill('admin'); await page.getByLabel('密码', { exact: true }).fill(config['knowledge.bootstrap.password']); await page.getByRole('button', { name: /^登\s*录$/ }).click();
  await page.getByRole('button', { name: '搜索资料', exact: true }).click(); await page.getByPlaceholder('输入文档标题或正文关键词').fill('制度验证更新标题'); await page.getByRole('button', { name: /^搜\s*索$/ }).click(); await page.getByRole('button', { name: '制度验证更新标题', exact: true }).click();
  await page.getByRole('button', { name: '管理有效期', exact: true }).click();
  const validityModal = page.getByRole('dialog', { name: '管理有效期与替代关系', exact: true });
  await validityModal.getByLabel('生效时间', { exact: true }).fill('2101-01-01T00:00');
  await validityModal.getByLabel('到期时间', { exact: true }).fill('2100-01-01T00:00');
  await validityModal.getByRole('button', { name: /^保\s*存$/ }).click(); await validityModal.getByText('到期时间必须晚于生效时间', { exact: true }).waitFor();
  await validityModal.getByLabel('生效时间', { exact: true }).fill('');
  await validityModal.getByRole('button', { name: /^保\s*存$/ }).click(); await validityModal.waitFor({ state: 'hidden' });
  const uiSaved = await get(owner, `/api/documents/${active}/metadata`); assert.ok(uiSaved.expiresAt.startsWith('2099-12-31') || uiSaved.expiresAt.startsWith('2100-01-01'));
  passed('负责人可在界面管理有效期，非法窗口在保存前明确拒绝');
  await page.screenshot({ path: path.join(root, 'docs/evidence/document-validity-desktop.png'), fullPage: false });
  await page.close(); page = writerPage;
  await input.fill('制度验证'); await page.getByRole('button', { name: /^搜\s*索$/ }).click();
  await page.getByText(/找到 \d+ 份资料/, { exact: true }).waitFor();
  async function select(name, label) { const target = page.getByRole('combobox', { name, exact: true }); await target.focus(); await target.press('ArrowDown'); await page.locator('.ant-select-dropdown:visible .ant-select-item-option').filter({ hasText: label }).click(); }
  await select('搜索知识库', '制度有效期验证库');
  await select('搜索文件类型', 'MD'); await until(async () => await page.locator('.search-result').count() === 1, 'Markdown filter');
  await page.getByRole('button', { name: '制度验证Markdown', exact: true }).waitFor();
  await page.getByLabel('更新起始日', { exact: true }).fill('2099-01-02'); await page.getByLabel('更新结束日', { exact: true }).fill('2099-01-01');
  await page.getByText('更新结束日不能早于起始日', { exact: true }).waitFor(); assert.equal(await page.locator('.search-result').count(), 0);
  await page.getByLabel('更新起始日', { exact: true }).fill(''); await page.getByLabel('更新结束日', { exact: true }).fill('');
  const localDay = await page.evaluate(() => {
    const now = new Date(), pad = value => String(value).padStart(2, '0');
    const day = `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`;
    const start = new Date(`${day}T00:00:00`), next = new Date(start);
    next.setDate(next.getDate() + 1);
    return { day, from: start.toISOString(), before: next.toISOString() };
  });
  const sameDayResponse = page.waitForResponse(response => {
    const url = new URL(response.url());
    return url.pathname === '/api/search/fulltext' && url.searchParams.get('updatedFrom') === localDay.from && url.searchParams.get('updatedBefore') === localDay.before;
  });
  await page.getByLabel('更新起始日', { exact: true }).fill(localDay.day);
  await page.getByLabel('更新结束日', { exact: true }).fill(localDay.day);
  const dayResponse = await sameDayResponse;
  assert.equal(dayResponse.status(), 200);
  const dayResults = await dayResponse.json();
  assert.equal(dayResults.total, 1); assert.deepEqual(dayResults.items.map(item => item.id), [markdown]);
  await page.getByRole('button', { name: '制度验证Markdown', exact: true }).waitFor();
  await select('搜索排序', '最近更新优先'); await page.getByRole('button', { name: '制度验证Markdown', exact: true }).waitFor();
  passed('搜索界面类型及排序可操作，非法日期拒绝，同日起止日按本机时区覆盖完整日并命中资料');
  await page.setViewportSize({ width: 390, height: 844 }); await until(async () => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'mobile search layout');
  await page.screenshot({ path: path.join(root, 'docs/evidence/metadata-search-mobile.png'), fullPage: false });
  assert.deepEqual(errors, []); passed('新增筛选在390px布局无溢出，浏览器无未处理异常');
  const expectedMetadata = await get(owner, `/api/documents/${active}/metadata`);
  const currentDocument = await get(owner, `/api/documents/${active}`);
  fs.writeFileSync(path.join(root, '.local/metadata-restore-fixture.json'), JSON.stringify({
    password, ownerName: 'admin', ownerPassword: config['knowledge.bootstrap.password'],
    readerName: 'qa_reader_metadata', library, document: active, oldDocument: old,
    restrictedSource: aclOld, secretTarget: aclTarget, futureDocument: future,
    expiredDocument: expired, expectedMetadata, currentTitle: currentDocument.title,
    contentSha256: currentDocument.sha256,
  }, null, 2));
  fs.writeFileSync(path.join(root, 'docs/evidence/metadata-search-e2e-summary.json'), JSON.stringify({ date: '2026-11-14', database: 'zhixu_security_test', passed: checks.length, failed: 0, checks }, null, 2));
  console.log(checks.length + ' metadata and search governance checks passed.');
}
main().catch(async error => { if (page) await page.screenshot({ path: path.join(root, '.local/metadata-search-failure.png'), fullPage: true }).catch(() => {}); console.error(String(error.stack || error.message).replaceAll(password, '[redacted]').replaceAll(config['knowledge.bootstrap.password'], '[redacted]')); process.exitCode = 1; }).finally(async () => { if (browser) await browser.close(); for (const context of clients) await context.dispose(); });
