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
  for (const [username, displayName] of [['qa_governance_writer', '治理编辑'], ['qa_governance_reader', '治理读者']]) await change(owner, 'post', '/api/admin/users', { username, displayName, password });
  const users = await get(owner, '/api/admin/users');
  const writerId = users.find(user => user.username === 'qa_governance_writer').id;
  const readerId = users.find(user => user.username === 'qa_governance_reader').id;
  const writer = await login('qa_governance_writer', password), reader = await login('qa_governance_reader', password);
  const library = (await (await change(owner, 'post', '/api/libraries', { name: '资料到期治理验证库', description: '仅隔离测试' })).json()).id;
  await change(owner, 'put', `/api/libraries/${library}/members`, { userId: writerId, role: 'REVIEWER', canDownload: true });
  await change(owner, 'put', `/api/libraries/${library}/members`, { userId: readerId, role: 'READER', canDownload: true });
  async function upload(title, publish = true) {
    const response = await writer.context.post(`/api/libraries/${library}/documents`, { headers: writer.headers, multipart: { file: { name: title + '.txt', mimeType: 'text/plain', buffer: Buffer.from('到期资料治理验证正文：' + title) } } });
    assert.equal(response.status(), 200); const id = (await response.json()).id;
    if (publish) { await change(writer, 'post', `/api/documents/${id}/transition`, { version: 0, action: 'submit' }); await change(owner, 'post', `/api/documents/${id}/transition`, { version: 1, action: 'approve' }); }
    return id;
  }
  const soon = await upload('即将到期的报销制度'), expired = await upload('已到期的管理办法');
  const noExpiry = await upload('没有到期限制的指南'), draft = await upload('尚未发布的到期资料', false);
  const future = new Date(Date.now() + 2 * 86400000).toISOString();
  const past = new Date(Date.now() - 86400000).toISOString();
  async function validity(id, expiresAt) { const value = await get(owner, `/api/documents/${id}/metadata`); return change(owner, 'put', `/api/documents/${id}/validity`, { effectiveFrom: null, expiresAt, replacementDocumentId: null, version: value.version }); }
  await validity(soon, future); await validity(expired, past); await validity(draft, past);
  let todos = await get(owner, '/api/governance-todos');
  assert.equal(todos.total, 2); assert.equal(todos.items.find(item => item.documentId === soon).stage, 'DUE_SOON'); assert.equal(todos.items.find(item => item.documentId === expired).stage, 'EXPIRED');
  assert.ok(todos.items.every(item => ![draft, noExpiry].includes(item.documentId)));
  passed('负责人仅看到已发布且设定到期的临期或过期资料，未发布与无限期资料不入待办');
  assert.equal((await get(writer, '/api/governance-todos')).total, 0); assert.equal((await get(reader, '/api/governance-todos')).total, 0);
  const before = await get(owner, `/api/documents/${soon}/metadata`);
  assert.equal((await writer.context.post(`/api/governance-todos/${soon}/acknowledge`, { headers: writer.headers, data: { expiresAt: future, stage: 'DUE_SOON' } })).status(), 404);
  const acknowledgement = { expiresAt: before.expiresAt, stage: 'DUE_SOON' };
  await change(owner, 'post', `/api/governance-todos/${soon}/acknowledge`, acknowledgement);
  await change(owner, 'post', `/api/governance-todos/${soon}/acknowledge`, acknowledgement);
  assert.equal((await get(owner, '/api/governance-todos?state=acknowledged')).total, 1);
  assert.equal((await get(owner, `/api/documents/${soon}/metadata`)).expiresAt, before.expiresAt);
  assert.equal((await get(owner, `/api/documents/${soon}/metadata`)).version, before.version);
  passed('非负责人不能确认，重复知悉幂等且不改变有效期或文档版本');
  const nextExpiry = new Date(Date.now() + 3 * 86400000).toISOString();
  await validity(soon, nextExpiry);
  assert.equal((await get(owner, '/api/governance-todos')).total, 2);
  assert.equal((await owner.context.post(`/api/governance-todos/${soon}/acknowledge`, { headers: owner.headers, data: acknowledgement })).status(), 409);
  passed('到期时间变更产生新的待知悉提醒，旧日期确认请求返回冲突');
  assert.equal((await owner.context.get('/api/governance-todos?state=wrong')).status(), 400);
  const paged = await get(owner, '/api/governance-todos?state=all&page=0&size=1'); assert.equal(paged.total, 2); assert.equal(paged.items.length, 1);
  passed('提醒分页保留授权总数，未知状态参数被拒绝');
  browser = await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  await page.goto('http://127.0.0.1:5174'); await page.getByLabel('账号', { exact: true }).fill('admin'); await page.getByLabel('密码', { exact: true }).fill(config['knowledge.bootstrap.password']); await page.getByRole('button', { name: /^登\s*录$/ }).click();
  await page.getByRole('button', { name: '治理待办', exact: true }).click();
  await page.getByRole('button', { name: '即将到期的报销制度', exact: true }).waitFor();
  await page.getByRole('button', { name: '已到期的管理办法', exact: true }).waitFor();
  const row = page.getByRole('row').filter({ hasText: '即将到期的报销制度' });
  await row.getByRole('button', { name: '查看资料', exact: true }).click();
  await page.getByRole('button', { name: '管理有效期', exact: true }).waitFor();
  await page.locator('.ant-drawer-close').click();
  await row.getByRole('button', { name: '标为知悉', exact: true }).click();
  await until(async () => await page.getByRole('button', { name: '即将到期的报销制度', exact: true }).count() === 0, 'acknowledgement removal');
  passed('治理待办可打开资料及有效期入口，确认后从待知悉列表移除');
  async function selectState(label) { const target = page.getByRole('combobox', { name: '治理提醒状态', exact: true }); await target.focus(); await target.press('ArrowDown'); await page.locator('.ant-select-dropdown:visible .ant-select-item-option').filter({ hasText: label }).click(); }
  await selectState('已知悉'); await page.getByRole('button', { name: '即将到期的报销制度', exact: true }).waitFor();
  assert.equal(await page.getByRole('button', { name: '标为知悉', exact: true }).count(), 0);
  await selectState('全部提醒'); await page.getByRole('button', { name: '已到期的管理办法', exact: true }).waitFor();
  await page.getByRole('heading', { name: '治理待办', exact: true }).click();
  await until(async () => await page.locator('.ant-select-dropdown:visible').count() === 0 && await page.locator('.ant-message-notice').count() === 0, 'clean screenshot state');
  await page.screenshot({ path: path.join(root, 'docs/evidence/governance-tasks-desktop.png'), fullPage: false });
  passed('已知悉和全部提醒筛选可用，已知悉项目不重复提供确认操作');
  await page.setViewportSize({ width: 390, height: 844 });
  await until(async () => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'mobile governance layout');
  await page.screenshot({ path: path.join(root, 'docs/evidence/governance-tasks-mobile.png'), fullPage: false });
  passed('治理待办在390px下页面无横向溢出，资料表可在自身范围滚动');
  const outage = route => route.fulfill({ status: 503, contentType: 'application/json', body: JSON.stringify({ message: '专项验证：提醒服务暂不可用' }) });
  await page.route('**/api/governance-todos?*', outage);
  await until(async () => await page.getByRole('button', { name: '刷新提醒', exact: true }).isEnabled(), 'refresh enabled');
  await page.getByRole('button', { name: '刷新提醒', exact: true }).click();
  await page.getByText('专项验证：提醒服务暂不可用', { exact: true }).waitFor();
  assert.equal(await page.getByRole('button', { name: '即将到期的报销制度', exact: true }).count(), 0);
  assert.equal(await page.getByRole('button', { name: '已到期的管理办法', exact: true }).count(), 0);
  await page.unroute('**/api/governance-todos?*', outage);
  await page.getByRole('button', { name: '刷新提醒', exact: true }).click();
  await page.getByRole('button', { name: '即将到期的报销制度', exact: true }).waitFor();
  passed('提醒刷新失败时隐藏之前的资料标题，服务恢复后可刷新重新显示');
  let expiredDocument = await get(owner, `/api/documents/${expired}`);
  await change(owner, 'put', `/api/documents/${expired}/access`, { restricted: true, userIds: [writerId], version: expiredDocument.version });
  assert.equal((await get(owner, '/api/governance-todos?state=all')).total, 1);
  await until(async () => await page.getByRole('button', { name: '已到期的管理办法', exact: true }).count() === 0, 'ACL polling removal');
  assert.equal((await owner.context.get(`/api/documents/${expired}`)).status(), 404);
  const access = await get(owner, `/api/documents/${expired}/access`);
  await change(owner, 'put', `/api/documents/${expired}/access`, { restricted: false, userIds: [], version: access.version });
  await page.getByRole('button', { name: '已到期的管理办法', exact: true }).waitFor({ timeout: 15000 });
  passed('文档阅读权限收紧后负责人待办也隐藏标题，界面轮询同步撤权与恢复');
  const currentLibrary = (await get(owner, '/api/libraries')).find(item => item.id === library);
  await change(owner, 'post', `/api/libraries/${library}/owner`, { userId: writerId, version: currentLibrary.version });
  assert.equal((await get(owner, '/api/governance-todos?state=all')).total, 0);
  const newOwnerTodos = await get(writer, '/api/governance-todos'); assert.equal(newOwnerTodos.total, 2);
  assert.ok(newOwnerTodos.items.every(item => !item.acknowledged));
  await page.getByRole('button', { name: '刷新提醒', exact: true }).click();
  await until(async () => await page.getByRole('button', { name: '即将到期的报销制度', exact: true }).count() === 0, 'transfer refresh');
  assert.equal(await page.getByRole('button', { name: '已到期的管理办法', exact: true }).count(), 0);
  passed('负责人交接后原负责人列表和界面清空，新负责人获得本人待知悉提醒');
  assert.deepEqual(errors, []);
  fs.writeFileSync(path.join(root, 'docs/evidence/governance-tasks-e2e-summary.json'), JSON.stringify({ date: '2026-11-14', database: 'zhixu_security_test', passed: checks.length, failed: 0, checks }, null, 2));
  console.log(checks.length + ' governance task API and browser checks passed.');
}
main().catch(async error => { if (page) await page.screenshot({ path: path.join(root, '.local/governance-tasks-failure.png'), fullPage: true }).catch(() => {}); console.error(String(error.stack || error.message).replaceAll(password, '[redacted]').replaceAll(config['knowledge.bootstrap.password'], '[redacted]')); process.exitCode = 1; }).finally(async () => { if (browser) await browser.close(); for (const context of clients) await context.dispose(); });
