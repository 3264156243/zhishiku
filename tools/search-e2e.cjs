const { chromium, request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const config = Object.fromEntries(fs.readFileSync(path.join(root, '.local/e2e.properties'), 'utf8').split(/\r?\n/).filter(line => line.includes('=')).map(line => { const i = line.indexOf('='); return [line.slice(0, i), line.slice(i + 1)]; }));
const password = 'Qa1!' + crypto.randomBytes(24).toString('base64url');
const clients = [], checks = [];
let browser, page;
const passed = name => checks.push({ name, result: 'passed' });
async function until(predicate, label) { const deadline = Date.now() + 60000; while (Date.now() < deadline) { if (await predicate()) return; await new Promise(resolve => setTimeout(resolve, 150)); } throw new Error('Timed out waiting for ' + label); }
async function login(username, secret) {
  const context = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(context);
  let csrf = await (await context.get('/api/auth/csrf')).json();
  assert.equal((await context.post('/api/auth/login', { form: { username, password: secret }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  csrf = await (await context.get('/api/auth/csrf')).json(); return { context, headers: { [csrf.headerName]: csrf.token } };
}
async function change(actor, method, url, data) { const response = await actor.context[method](url, { headers: actor.headers, data }); assert.equal(response.status(), 200, url); return response; }
async function main() {
  const owner = await login('admin', config['knowledge.bootstrap.password']);
  for (const [username, displayName] of [['qa_writer_search', '搜索编辑'], ['qa_reader_search', '搜索读者']]) await change(owner, 'post', '/api/admin/users', { username, displayName, password });
  const users = await (await owner.context.get('/api/admin/users')).json();
  const writerId = users.find(user => user.username === 'qa_writer_search').id;
  const readerId = users.find(user => user.username === 'qa_reader_search').id;
  const ownerId = users.find(user => user.username === 'admin').id;
  const writer = await login('qa_writer_search', password), reader = await login('qa_reader_search', password);
  const capabilities = await (await reader.context.get('/api/search/capabilities')).json(); assert.ok(['mysql-ngram', 'mysql-contains-compat'].includes(capabilities.engine)); assert.equal(capabilities.fulltext, capabilities.engine === 'mysql-ngram'); passed('真实MySQL报告当前检索能力，明确区分原生全文与兼容匹配');
  const library = (await (await change(owner, 'post', '/api/libraries', { name: '搜索制度验证库', description: '全文、筛选和授权' })).json()).id;
  const foreign = (await (await change(owner, 'post', '/api/libraries', { name: '搜索隔离验证库', description: '未授权资料' })).json()).id;
  const other = (await (await change(owner, 'post', '/api/libraries', { name: '搜索财务验证库', description: '切换筛选范围' })).json()).id;
  for (const libraryId of [library, foreign, other]) await change(owner, 'put', `/api/libraries/${libraryId}/members`, { userId: writerId, role: 'REVIEWER', canDownload: true });
  for (const libraryId of [library, other]) await change(owner, 'put', `/api/libraries/${libraryId}/members`, { userId: readerId, role: 'READER', canDownload: true });
  const folder1 = (await (await change(owner, 'post', `/api/libraries/${library}/folders`, { name: '制度目录', parentId: null, version: 0 })).json()).id;
  const folder2 = (await (await change(owner, 'post', `/api/libraries/${library}/folders`, { name: '流程目录', parentId: null, version: 0 })).json()).id;
  const tag1 = (await (await change(owner, 'post', `/api/libraries/${library}/tags`, { name: '财务标签', version: 0 })).json()).id;
  const tag2 = (await (await change(owner, 'post', `/api/libraries/${library}/tags`, { name: '研发标签', version: 0 })).json()).id;
  const otherFolder = (await (await change(owner, 'post', `/api/libraries/${other}/folders`, { name: '其他目录', parentId: null, version: 0 })).json()).id;
  async function upload(libraryId, title, content, publish = true) {
    const response = await writer.context.post(`/api/libraries/${libraryId}/documents`, { headers: writer.headers, multipart: { file: { name: title + '.txt', mimeType: 'text/plain', buffer: Buffer.from(content) } } }); assert.equal(response.status(), 200); const id = (await response.json()).id;
    if (publish) { await change(writer, 'post', `/api/documents/${id}/transition`, { version: 0, action: 'submit' }); await change(owner, 'post', `/api/documents/${id}/transition`, { version: 1, action: 'approve' }); }
    return id;
  }
  const documents = [];
  for (let index = 1; index <= 23; index++) {
    const id = await upload(library, `差旅制度${String(index).padStart(2, '0')}`, `差旅住宿标准${index}元，需要审批。<script>window.__searchXss=true</script> 请按制度申请。`); documents.push(id);
    if (index <= 3) await change(writer, 'put', `/api/documents/${id}/organization`, { folderId: index === 3 ? folder2 : folder1, tagIds: [index === 2 ? tag2 : tag1], version: 2 });
  }
  const restricted = await upload(library, '差旅受限资料', '差旅受限内容，不得出现在读者结果中。');
  await change(owner, 'put', `/api/documents/${restricted}/access`, { restricted: true, userIds: [ownerId, writerId], version: 2 });
  const draft = await upload(library, '差旅草稿资料', '差旅未发布正文。', false);
  const privateDocument = await upload(foreign, '差旅隔离资料', '差旅跨库秘密内容。');
  await upload(other, '财务核算制度', '财务核算流程。');
  const first = await (await reader.context.get('/api/search/fulltext?q=' + encodeURIComponent('差旅'))).json();
  assert.equal(first.total, 23, 'initial fulltext total'); assert.equal(first.items.length, 20); assert.equal(first.engine, capabilities.engine);
  assert.ok(first.items.every(item => ![restricted, draft, privateDocument].includes(item.id) && typeof item.snippet === 'string' && !Object.hasOwn(item, 'objectKey')));
  passed('全文候选、总数和摘要均过滤草稿、白名单及未授权知识库');
  const cross = await reader.context.get(`/api/search/fulltext?q=${encodeURIComponent('差旅')}&libraryId=${library}&folderId=${otherFolder}`); assert.ok([400, 404].includes(cross.status())); passed('跨库目录过滤在服务端拒绝');
  const short = await (await reader.context.get('/api/search/fulltext?q=' + encodeURIComponent('差'))).json(); assert.equal(short.engine, 'contains-short-query');
  const exact = await (await reader.context.get('/api/search/fulltext?q=' + encodeURIComponent('差旅') + '&mode=exact')).json(); assert.equal(exact.engine, 'contains-explicit'); assert.equal(exact.total, 23, 'explicit contains total'); passed('单字回退和显式精确匹配均标明实际引擎');
  browser = await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } }); const errors = []; page.on('pageerror', error => errors.push(error.message));
  await page.goto('http://127.0.0.1:5174'); await page.getByLabel('账号', { exact: true }).fill('qa_reader_search'); await page.getByLabel('密码', { exact: true }).fill(password); await page.getByRole('button', { name: /^登\s*录$/ }).click(); await page.getByRole('button', { name: '搜索资料', exact: true }).click();
  const input = page.getByPlaceholder('输入文档标题或正文关键词');
  await input.fill('差旅'); await page.getByRole('button', { name: /^搜\s*索$/ }).click(); await page.getByText('找到 23 份资料', { exact: true }).waitFor();
  assert.equal(await page.locator('.search-result').count(), 20); assert.ok(await page.locator('.search-result mark').count() > 0); assert.ok((await page.locator('.search-result mark').allTextContents()).every(text => text === '差旅'));
  assert.equal(await page.evaluate(() => window.__searchXss), undefined);
  assert.equal(await page.locator('.search-result').getByText('<script>window.__searchXss=true</script>').count(), 0);
  passed('搜索列表高亮中文标题命中，正文不在列表铺开');
  await page.screenshot({ path: path.join(root, 'docs/evidence/fulltext-search-desktop.png'), fullPage: false });
  await page.locator('.search-pagination .ant-pagination-next button').click(); await until(async () => await page.locator('.search-result').count() === 3, 'second search page'); passed('授权结果分页保持23项总数，第二页显示3项');
  async function select(name, label) { await page.getByRole('combobox', { name, exact: true }).focus(); await page.getByRole('combobox', { name, exact: true }).press('ArrowDown'); await page.locator('.ant-select-dropdown:visible .ant-select-item-option').filter({ hasText: label }).click(); }
  await select('搜索知识库', '搜索制度验证库'); await page.getByText('找到 23 份资料', { exact: true }).waitFor();
  await select('搜索目录', '制度目录'); await page.getByText('找到 2 份资料', { exact: true }).waitFor(); await select('搜索标签', '财务标签'); await page.getByText('找到 1 份资料', { exact: true }).waitFor(); await page.getByRole('button', { name: '差旅制度01', exact: true }).waitFor(); passed('知识库、目录和标签可组合过滤并重置分页');
  await page.getByText('精确包含', { exact: true }).click(); await page.getByText('找到 1 份资料', { exact: true }).waitFor(); passed('精确包含模式沿用相同授权范围与组合筛选');
  await select('搜索知识库', '搜索财务验证库'); await page.getByText('找到 0 份资料', { exact: true }).waitFor(); assert.equal(await page.locator('.search-result').count(), 0);
  assert.equal(await page.getByRole('combobox', { name: '搜索目录', exact: true }).inputValue(), ''); assert.equal(await page.getByRole('combobox', { name: '搜索标签', exact: true }).inputValue(), ''); passed('切换知识库清空目录、标签和陈旧结果');
  await select('搜索知识库', '搜索制度验证库'); await page.getByText('全文检索', { exact: true }).click();
  await input.fill('差'); await page.getByRole('button', { name: /^搜\s*索$/ }).click(); await page.getByText('关键词较短，本次按输入文字进行包含匹配。', { exact: true }).waitFor(); passed('界面显示短关键词的实际匹配方式');
  await input.fill('差旅'); await page.getByRole('button', { name: /^搜\s*索$/ }).click(); await page.getByText('找到 23 份资料', { exact: true }).waitFor();
  let releaseDelayed;
  let delayedSeen;
  const delayedGate = new Promise(resolve => { releaseDelayed = resolve; });
  const delayedReached = new Promise(resolve => { delayedSeen = resolve; });
  const failedRequests = [];
  page.on('requestfailed', request => { failedRequests.push(request.url()); });
  const delayedPattern = '**/api/search/fulltext?*';
  const delayHandler = async route => {
    if (new URL(route.request().url()).searchParams.get('q') !== '延迟差旅检索') return route.continue();
    delayedSeen();
    await delayedGate;
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(first) }).catch(() => {});
  };
  await page.route(delayedPattern, delayHandler);
  await input.fill('延迟差旅检索'); await page.getByRole('button', { name: /^搜\s*索$/ }).click();
  await Promise.race([delayedReached, new Promise((_, reject) => setTimeout(() => reject(new Error('Delayed search request not reached')), 15000))]);
  await input.fill('不存在的财务测试词'); await page.getByRole('button', { name: /^搜\s*索$/ }).click();
  await page.getByText('找到 0 份资料', { exact: true }).waitFor();
  releaseDelayed(); await page.unroute(delayedPattern, delayHandler);
  await until(async () => failedRequests.some(url => new URL(url).searchParams.get('q') === '延迟差旅检索'), 'obsolete request abort');
  assert.equal(await page.locator('.search-result').count(), 0);
  passed('查询变化取消旧请求，迟到响应不会覆盖新结果');
  await input.fill('差旅'); await page.getByRole('button', { name: /^搜\s*索$/ }).click(); await page.getByText('找到 23 份资料', { exact: true }).waitFor();
  await page.setViewportSize({ width: 390, height: 844 }); await until(async () => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'mobile search layout'); await page.screenshot({ path: path.join(root, 'docs/evidence/fulltext-search-mobile.png'), fullPage: false }); passed('手机搜索条件与列表布局无横向溢出');
  await page.locator('.search-result .document-link').filter({ hasText: '差旅制度' }).first().click(); await page.getByRole('button', { name: '内容版本', exact: true }).waitFor(); await page.locator('.ant-drawer-close').click(); passed('搜索结果复用受控文档阅读入口');
  const onlyBody = await upload(library, '内容很长的文件'.repeat(11), '正文目标词\n<br>不在列表显示\n'.repeat(180));
  await upload(library, '正文目标词', '其他文字');
  await change(writer, 'put', `/api/documents/${onlyBody}/organization`, { folderId: folder1, tagIds: [], version: 2 });
  await input.fill('正文目标词'); await page.getByRole('button', { name: /^搜\s*索$/ }).click();
  await page.getByText('找到 2 份资料', { exact: true }).waitFor();
  const bodyHit = page.locator('.search-result').filter({ hasText: '正文命中' });
  assert.equal(await bodyHit.count(), 1);
  await bodyHit.getByText(/制度目录/).waitFor();
  assert.equal(await bodyHit.getByText(/不在列表显示/).count(), 0);
  const rowHeights = await page.locator('.search-result').evaluateAll(rows => rows.map(row => row.getBoundingClientRect().height));
  assert.equal(new Set(rowHeights).size, 1);
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, 'docs/evidence/compact-search-mobile.png'), fullPage: true });
  await bodyHit.getByRole('button', { name: /^内容很长的文件/ }).click();
  await page.locator('.source-text mark').first().waitFor();
  await page.locator('.ant-drawer-close').click();
  await input.fill('差旅'); await page.getByRole('button', { name: /^搜\s*索$/ }).click();
  await page.getByText('找到 23 份资料', { exact: true }).waitFor();
  passed('仅正文命中显示标记、目录及固定行高，文本查看器突出命中内容');
  await change(owner, 'delete', `/api/libraries/${library}/members/${readerId}`);
  const revoked = await reader.context.get('/api/search/fulltext?q=' + encodeURIComponent('差旅')); assert.equal(revoked.status(), 200); const revokedResult = await revoked.json(); assert.equal(revokedResult.total, 0); assert.deepEqual(revokedResult.items, []);
  assert.equal((await reader.context.get(`/api/documents/${documents[0]}`)).status(), 404); passed('撤销成员后全文数量、摘要与阅读同步受控');
  await page.evaluate(() => window.dispatchEvent(new Event('visibilitychange')));
  await page.getByText('所选知识库的访问范围已变化，请重新选择搜索范围', { exact: true }).waitFor();
  assert.equal(await page.locator('.search-result').count(), 0);
  passed('范围元数据返回无权访问时立即隐藏缓存摘要并提示重选范围');
  await page.getByRole('button', { name: /^搜\s*索$/ }).click(); await until(async () => await page.locator('.search-result').count() === 0, 'revoked search UI'); passed('重新搜索清除已撤权资料的旧界面结果');
  assert.deepEqual(errors, []); passed('全文搜索产品界面无未处理浏览器异常');
  fs.writeFileSync(path.join(root, 'docs/evidence/search-e2e-summary.json'), JSON.stringify({ date: new Date().toISOString().slice(0, 10), recordedAt: new Date().toISOString(), database: 'zhixu_security_test', passed: checks.length, failed: 0, checks }, null, 2)); console.log(checks.length + ' fulltext search checks passed.');
}
main().catch(async error => { if (page) await page.screenshot({ path: path.join(root, '.local/search-e2e-failure.png'), fullPage: true }).catch(() => {}); console.error(String(error.stack || error.message).replaceAll(password, '[redacted]').replaceAll(config['knowledge.bootstrap.password'], '[redacted]')); process.exitCode = 1; }).finally(async () => { if (browser) await browser.close(); for (const client of clients) await client.dispose(); });
