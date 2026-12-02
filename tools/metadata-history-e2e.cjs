const { chromium, request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), crypto = require('crypto'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const config = Object.fromEntries(fs.readFileSync(path.join(root, '.local/e2e.properties'), 'utf8').split(/\r?\n/).filter(line => line.includes('=')).map(line => { const n = line.indexOf('='); return [line.slice(0, n), line.slice(n + 1)]; }));
const address = new URL(config['spring.datasource.url'].replace(/^jdbc:/, ''));
assert.equal(address.hostname, '127.0.0.1'); assert.equal(address.port, '3306'); assert.equal(address.pathname, '/zhixu_security_test');
const password = 'Qa1!' + crypto.randomBytes(24).toString('base64url'), checks = [], clients = [];
let browser, page;
const passed = name => checks.push({ name, result: 'passed' });
async function until(predicate, label) { const deadline = Date.now() + 15000; while (Date.now() < deadline) { if (await predicate()) return; await new Promise(resolve => setTimeout(resolve, 120)); } throw new Error('Timed out: ' + label); }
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
  for (const [username, displayName] of [['qa_history_editor', '资料历史编辑'], ['qa_history_reader', '资料历史读者']]) await change(owner, 'post', '/api/admin/users', { username, displayName, password });
  const users = await get(owner, '/api/admin/users'), editorId = users.find(item => item.username === 'qa_history_editor').id, readerId = users.find(item => item.username === 'qa_history_reader').id, ownerId = users.find(item => item.username === 'admin').id;
  const editor = await login('qa_history_editor', password), reader = await login('qa_history_reader', password);
  const library = (await (await change(owner, 'post', '/api/libraries', { name: '资料信息历史验证库', description: '专用历史与权限样本' })).json()).id;
  await change(owner, 'put', `/api/libraries/${library}/members`, { userId: editorId, role: 'REVIEWER', canDownload: true });
  await change(owner, 'put', `/api/libraries/${library}/members`, { userId: readerId, role: 'READER', canDownload: true });
  async function upload(title) {
    const response = await editor.context.post(`/api/libraries/${library}/documents`, { headers: editor.headers, multipart: { file: { name: title + '.txt', mimeType: 'text/plain', buffer: Buffer.from('资料历史验证正文：' + title) } } });
    assert.equal(response.status(), 200); const id = (await response.json()).id;
    await change(editor, 'post', `/api/documents/${id}/transition`, { version: 0, action: 'submit' });
    await change(owner, 'post', `/api/documents/${id}/transition`, { version: 1, action: 'approve' }); return id;
  }
  const document = await upload('历史验证原始制度'), target = await upload('历史验证受限替代目标');
  const historyUrl = `/api/documents/${document}/metadata/history`, metadataUrl = `/api/documents/${document}/metadata`;
  const before = await get(owner, `/api/documents/${document}`);
  assert.equal((await get(owner, metadataUrl)).canViewHistory, true);
  for (const actor of [editor, reader]) { assert.equal((await get(actor, metadataUrl)).canViewHistory, false); assert.equal((await actor.context.get(historyUrl)).status(), 403); }
  assert.equal((await get(owner, historyUrl)).total, 0);
  passed('仅当前负责人且原文可读可查看历史，新资料未修改前不补造旧记录');
  const title = '历史验证更新制度', xss = '<script>window.__historyXss=true</script>最初来源';
  let value = await get(editor, metadataUrl);
  await change(editor, 'put', metadataUrl, { title, source: xss, attribution: '制度编写组', version: value.version });
  let data = await get(owner, historyUrl);
  assert.equal(data.total, 2); assert.equal(data.items[0].kind, 'METADATA_SAVED');
  assert.equal(data.items[1].kind, 'INITIAL_BASELINE'); assert.equal(data.items[1].actorName, null); assert.equal(data.items[1].before, null);
  assert.equal(data.items[0].before.title, '历史验证原始制度'); assert.equal(data.items[0].after.title, title);
  assert.equal(data.items[0].after.documentVersion, data.items[0].before.documentVersion + 1);
  const failed = await editor.context.put(metadataUrl, { headers: editor.headers, data: { title: '过时请求', source: '', attribution: '', version: value.version } }); assert.equal(failed.status(), 409);
  assert.equal((await get(owner, historyUrl)).total, 2);
  passed('首次保存记录基线及前后快照，版本冲突不增加历史，操作者与状态版本可追踪');
  async function validity(expiresAt) { value = await get(owner, metadataUrl); await change(owner, 'put', `/api/documents/${document}/validity`, { effectiveFrom: null, expiresAt, replacementDocumentId: target, version: value.version }); }
  await validity('2099-12-31T00:00:00.100000Z'); await validity('2099-12-31T00:00:00.100001Z');
  data = await get(owner, historyUrl); assert.equal(data.items[0].kind, 'VALIDITY_SAVED');
  assert.ok(data.items[0].changedFields.includes('expiresAt')); assert.notEqual(data.items[0].before.expiresAt, data.items[0].after.expiresAt);
  value = await get(owner, `/api/documents/${target}/metadata`);
  await change(owner, 'put', `/api/documents/${target}/access`, { restricted: true, userIds: [editorId], version: value.version });
  data = await get(owner, historyUrl);
  for (const item of data.items) for (const snapshot of [item.before, item.after].filter(Boolean)) if (snapshot.replacementRestricted) { assert.equal(snapshot.replacementDocumentId, null); assert.equal(snapshot.replacementTitle, null); }
  assert.ok(data.items.some(item => item.after.replacementRestricted)); assert.ok(!JSON.stringify(data).includes('历史验证受限替代目标'));
  passed('有效期微秒变化可追溯，历史快照按当前权限遮蔽受限目标编号及标题');
  for (let index = 0; index < 10; index++) { value = await get(editor, metadataUrl); await change(editor, 'put', metadataUrl, { title, source: '历史记录第' + index + '次', attribution: '制度编写组', version: value.version }); }
  value = await get(editor, metadataUrl); await change(editor, 'put', metadataUrl, { title: value.title, source: value.source, attribution: value.attribution, version: value.version });
  data = await get(owner, historyUrl + '?size=50'); assert.equal(data.total, 15); assert.deepEqual(data.items[0].changedFields, []);
  const first = await get(owner, historyUrl + '?page=0&size=2'), second = await get(owner, historyUrl + '?page=1&size=2');
  assert.equal(first.total, 15); assert.equal(second.items.length, 2); assert.ok(first.items.every(item => !second.items.some(other => other.id === item.id)));
  assert.equal((await owner.context.get(historyUrl + '?page=-1')).status(), 400);
  const after = await get(owner, `/api/documents/${document}`); assert.equal(after.sha256, before.sha256); assert.equal(after.content, before.content); assert.equal(after.authorId, before.authorId);
  passed('分页无重复、无变化保存如实记录且字段为空，原件正文及上传账号不变');
  let currentLibrary = (await get(owner, '/api/libraries')).find(item => item.id === library);
  await change(owner, 'post', `/api/libraries/${library}/lifecycle`, { action: 'archive', version: currentLibrary.version });
  assert.equal((await get(owner, metadataUrl)).canViewHistory, true); assert.equal((await get(owner, historyUrl)).total, 15);
  currentLibrary = (await get(owner, '/api/libraries')).find(item => item.id === library);
  await change(owner, 'post', `/api/libraries/${library}/lifecycle`, { action: 'activate', version: currentLibrary.version });
  passed('归档库负责人可只读查看历史，历史读取不要求库可写');
  browser = await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } }); const errors = []; page.on('pageerror', error => errors.push(error.message));
  await page.goto('http://127.0.0.1:5174'); await page.getByLabel('账号', { exact: true }).fill('admin'); await page.getByLabel('密码', { exact: true }).fill(config['knowledge.bootstrap.password']); await page.getByRole('button', { name: /^登\s*录$/ }).click();
  await page.getByRole('button', { name: '搜索资料', exact: true }).click(); await page.getByPlaceholder('输入文档标题或正文关键词').fill(title);
  await page.getByLabel('包含未生效、过期及已替代资料', { exact: true }).check(); await page.getByRole('button', { name: /^搜\s*索$/ }).click(); await page.getByRole('button', { name: title, exact: true }).click();
  await page.getByRole('button', { name: '资料信息变更历史', exact: true }).click(); const drawer = page.locator('.metadata-history-drawer');
  await drawer.getByText('共 15 条记录', { exact: true }).waitFor(); await drawer.getByText('本次保存未改变所列字段，资料状态版本已更新。', { exact: true }).waitFor();
  await drawer.locator('.ant-pagination-next').click(); await drawer.getByRole('heading', { name: '首次修改前基线', exact: true }).waitFor();
  await drawer.getByText(xss, { exact: true }).first().waitFor(); await drawer.getByText('目标资料访问受限', { exact: true }).first().waitFor();
  assert.equal(await page.evaluate(() => window.__historyXss), undefined);
  assert.ok(await drawer.getByText(/UTC 2099-12-31T00:00:00\.100001Z/).count() > 0);
  async function stableDrawerLayout(width, height) {
    let previous = '', consecutive = 0, observed;
    const inside = box => box && box.x >= -0.5 && box.y >= -0.5 && box.x + box.width <= width + 0.5 && box.y + box.height <= height + 0.5;
    await until(async () => {
      const [wrapper, heading, close] = await Promise.all([
        drawer.locator('.ant-drawer-content-wrapper').boundingBox(),
        drawer.locator('.ant-drawer-title').boundingBox(),
        drawer.locator('.ant-drawer-close').boundingBox(),
      ]);
      if (!inside(wrapper) || !inside(heading) || !inside(close) || wrapper.width < Math.min(900, width) - 1) { consecutive = 0; previous = ''; return false; }
      const current = JSON.stringify([wrapper, heading, close].map(box => [box.x, box.y, box.width, box.height].map(value => Math.round(value * 100) / 100)));
      consecutive = current === previous ? consecutive + 1 : 1; previous = current;
      observed = { viewport: { width, height }, wrapper, heading, close, stableSamples: consecutive };
      return consecutive >= 3 && await drawer.locator('.ant-drawer-close').isEnabled();
    }, 'drawer wrapper, heading and close contained and geometrically stable');
    return observed;
  }
  await drawer.locator('.ant-drawer-body').evaluate(element => { element.scrollTop = 0; });
  const desktopLayout = await stableDrawerLayout(1440, 1000);
  await page.screenshot({ path: path.join(root, 'docs/evidence/metadata-history-desktop.png'), fullPage: false });
  passed('历史抽屉展示分页、基线、保存前后及完整微秒UTC时间，来源文本安全呈现');
  await page.setViewportSize({ width: 390, height: 844 }); await stableDrawerLayout(390, 844);
  await drawer.locator('.ant-drawer-close').click();
  await drawer.locator('.ant-drawer-content-wrapper').waitFor({ state: 'hidden' });
  await page.getByRole('button', { name: '资料信息变更历史', exact: true }).click();
  await drawer.getByText('本次保存未改变所列字段，资料状态版本已更新。', { exact: true }).waitFor();
  await drawer.locator('.ant-pagination-next').click(); await drawer.getByRole('heading', { name: '首次修改前基线', exact: true }).waitFor();
  await drawer.locator('.ant-drawer-body').evaluate(element => { element.scrollTop = 0; });
  const mobileLayout = await stableDrawerLayout(390, 844);
  await until(async () => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'mobile page width');
  assert.ok(await drawer.locator('.ant-drawer-body').evaluate(element => element.scrollWidth <= element.clientWidth));
  await page.screenshot({ path: path.join(root, 'docs/evidence/metadata-history-mobile.png'), fullPage: false });
  passed('历史抽屉在390px下完整位于视口，标题可见且关闭重开可用，稳定后截图并检查正文无横向溢出');
  const outage = route => route.fulfill({ status: 503, contentType: 'application/json', body: JSON.stringify({ message: 'history fixture unavailable' }) });
  await page.route('**/api/documents/*/metadata/history?*', outage); await drawer.getByRole('button', { name: '刷新变更历史', exact: true }).click();
  await drawer.getByText('变更历史读取失败', { exact: true }).waitFor(); assert.equal(await drawer.locator('.metadata-history-entry').count(), 0);
  await page.unroute('**/api/documents/*/metadata/history?*', outage); await drawer.getByRole('button', { name: '刷新变更历史', exact: true }).click(); await drawer.getByRole('heading', { name: '首次修改前基线', exact: true }).waitFor();
  passed('历史刷新失败清空旧快照，服务恢复后可刷新重新查看');
  value = await get(owner, metadataUrl); await change(owner, 'put', `/api/documents/${document}/access`, { restricted: true, userIds: [editorId], version: value.version });
  assert.equal((await owner.context.get(historyUrl)).status(), 404); await drawer.getByText('历史访问范围已变化', { exact: true }).waitFor({ timeout: 15000 }); assert.equal(await drawer.locator('.metadata-history-entry').count(), 0);
  let access = await get(owner, `/api/documents/${document}/access`); await change(owner, 'put', `/api/documents/${document}/access`, { restricted: false, userIds: [], version: access.version });
  await drawer.getByRole('button', { name: '刷新变更历史', exact: true }).click(); await drawer.getByRole('heading', { name: '首次修改前基线', exact: true }).waitFor();
  passed('负责人原文阅读权限被撤销后历史接口404且轮询清屏，权限恢复后可重新读取');
  currentLibrary = (await get(owner, '/api/libraries')).find(item => item.id === library);
  await change(owner, 'post', `/api/libraries/${library}/owner`, { userId: editorId, version: currentLibrary.version });
  assert.equal((await owner.context.get(historyUrl)).status(), 403); assert.equal((await get(editor, historyUrl)).total, 15);
  await drawer.getByText('历史访问范围已变化', { exact: true }).waitFor({ timeout: 15000 }); assert.equal(await drawer.locator('.metadata-history-entry').count(), 0);
  currentLibrary = (await get(editor, '/api/libraries')).find(item => item.id === library);
  await change(editor, 'post', `/api/libraries/${library}/owner`, { userId: ownerId, version: currentLibrary.version });
  passed('负责人交接同步转移历史查看范围，原负责人旧快照隐藏');
  assert.deepEqual(errors, []);
  const expectedHistory = await get(owner, historyUrl + '?size=50'), expectedDocument = await get(owner, `/api/documents/${document}`);
  fs.writeFileSync(path.join(root, '.local/metadata-history-fixture.json'), JSON.stringify({ schema: 'zhixu_security_test', library, document, target,
    ownerName: 'admin', ownerPassword: config['knowledge.bootstrap.password'], editorName: 'qa_history_editor', readerName: 'qa_history_reader', password,
    expectedHistory, contentSha256: expectedDocument.sha256, currentTitle: expectedDocument.title }, null, 2));
  fs.writeFileSync(path.join(root, 'docs/evidence/metadata-history-e2e-summary.json'), JSON.stringify({ date: '2026-11-14', database: 'zhixu_security_test', passed: checks.length, failed: 0, checks, layouts: { desktop: desktopLayout, mobile: mobileLayout } }, null, 2));
  console.log(checks.length + ' metadata history API and browser checks passed.');
}
main().catch(async error => { if (page) await page.screenshot({ path: path.join(root, '.local/metadata-history-failure.png'), fullPage: true }).catch(() => {}); console.error(String(error.stack || error.message).replaceAll(password, '[redacted]').replaceAll(config['knowledge.bootstrap.password'], '[redacted]')); process.exitCode = 1; }).finally(async () => { if (browser) await browser.close(); for (const client of clients) await client.dispose(); });
