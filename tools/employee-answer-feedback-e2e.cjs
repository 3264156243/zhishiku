// Development integration evidence only: this does not close the TC-082 manager workflow.
// Requires the isolated test,round136-fixture API, mock answer provider and offline vector fixture.
const fs = require('node:fs'), path = require('node:path'), assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto'), { pathToFileURL } = require('node:url');
const root = path.resolve(__dirname, '..');
assert(process.argv[2], 'Supply the private isolated fixture directory');
const run = path.resolve(process.argv[2]);
assert(run.startsWith(path.join(root, '.local') + path.sep), 'Fixture directory must stay inside .local');
const modules = process.env.PLAYWRIGHT_MODULE || path.join(fs.readFileSync(path.join(root, '.local/p5-current-acceptance-path.txt'), 'utf8').trim(), 'node_modules/playwright');
const { chromium, request } = require(modules), api = 'http://127.0.0.1:18102', ui = 'http://127.0.0.1:4197';
const secrets = [fs.readFileSync(path.join(run, 'bootstrap.txt'), 'utf8').trim()], contexts = [], checks = [], errors = [];
assert(secrets[0], 'Missing bootstrap password');
let browser, page, server, failure, browserVersion;
const clean = error => secrets.reduce((text, secret) => text.replaceAll(secret, '[redacted]'), String(error.stack || error)).slice(0, 3500);
const button = (scope, name) => scope.getByRole('button', { name, exact: typeof name === 'string' });
const note = (name, detail = {}) => { checks.push({ name, status: 'passed', ...detail }); console.log('PASS ' + name); };
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
async function response(actor, method, endpoint, data) {
  return actor.http[method]('/api' + endpoint, { headers: actor.headers, ...(data === undefined ? {} : { data }) });
}
async function call(actor, method, endpoint, data, expected = 200) {
  const result = await response(actor, method, endpoint, data);
  assert.equal(result.status(), expected, method + ' ' + endpoint);
  const text = await result.text();
  return result.ok() && text ? JSON.parse(text) : null;
}
async function login(username, password) {
  const http = await request.newContext({ baseURL: api }); contexts.push(http);
  async function csrf() {
    const result = await http.get('/api/auth/csrf'); assert.equal(result.status(), 200);
    const token = await result.json(); return { [token.headerName]: token.token };
  }
  const result = await http.post('/api/auth/login', { form: { username, password }, headers: await csrf() });
  assert.equal(result.status(), 200, 'fixture login');
  const actor = { http, username, password, headers: await csrf() };
  actor.user = await call(actor, 'get', '/auth/me'); return actor;
}
async function account(owner, suffix) {
  const initial = 'Init!' + randomUUID(), password = 'Use!' + randomUUID(), username = 'answer_feedback_' + suffix;
  secrets.push(initial, password);
  await call(owner, 'post', '/admin/users', { username, password: initial, displayName: username });
  const actor = await login(username, initial);
  await call(actor, 'post', '/auth/password', { currentPassword: initial, newPassword: password });
  return login(username, password);
}
async function until(test, description, timeout = 12000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) { if (await test()) return; await delay(100); }
  throw new Error('Timed out: ' + description);
}
async function publish(owner, author, library) {
  const result = await author.http.post('/api/libraries/' + library + '/documents', {
    headers: author.headers,
    multipart: { file: { name: '差旅报销反馈测试.md', mimeType: 'text/markdown', buffer: Buffer.from('# 差旅报销\n\n上海住宿上限500元每天。出差报销需提交住宿发票。') } },
  });
  assert.equal(result.status(), 200); const { id } = await result.json();
  await until(async () => (await call(author, 'get', '/documents/' + id)).parseState === 'READY', 'synthetic source parsed');
  let current = await call(author, 'get', '/documents/' + id);
  await call(author, 'post', '/documents/' + id + '/transition', { action: 'submit', version: current.version });
  current = await call(owner, 'get', '/documents/' + id);
  await call(owner, 'post', '/documents/' + id + '/transition', { action: 'approve', version: current.version });
  return id;
}
async function screenshot(name) {
  await page.screenshot({ path: path.join(run, 'employee-feedback-' + name + '.png'), animations: 'disabled' });
}

async function main() {
  const owner = await login('round136_admin', secrets[0]);
  const author = await account(owner, 'editor'), reader = await account(owner, 'reader'), stranger = await account(owner, 'other');
  const { id: library } = await call(owner, 'post', '/libraries', { name: '员工反馈合成验收库', description: '仅隔离开发验证' });
  await call(owner, 'put', '/libraries/' + library + '/members', { userId: author.user.id, role: 'EDITOR' });
  for (const actor of [reader, stranger]) await call(owner, 'put', '/libraries/' + library + '/members', { userId: actor.user.id, role: 'READER', canDownload: false });
  const source = await publish(owner, author, library);
  const conversation = await call(reader, 'post', '/conversations/scoped', { title: '员工回答评价合成验收', libraryIds: [library] });
  const generated = await call(reader, 'post', '/conversations/' + conversation.id + '/turns', {
    version: conversation.version ?? 0, requestId: randomUUID(), question: '差旅报销',
  });
  const turn = generated.turns.at(-1);
  assert(turn.evidence.some(item => item.documentId === source && !item.unavailable), 'Feedback revocation test requires a real authorized source citation');
  const endpoint = '/conversations/' + conversation.id + '/turns/' + turn.id + '/feedback';
  assert.equal((await call(reader, 'get', endpoint)).current.state, 'EMPTY');
  note('真实上传、解析、独立审核及授权引用，mock仅用于生成回答协议');

  const { preview } = await import(pathToFileURL(path.join(root, 'frontend/node_modules/vite/dist/node/index.js')));
  process.chdir(path.join(root, 'frontend')); process.env.KNOWLEDGE_API_TARGET = api;
  server = await preview({ root: path.join(root, 'frontend'), preview: { host: '127.0.0.1', port: 4197, strictPort: true } });
  browser = await chromium.launch({ channel: 'msedge' }); browserVersion = browser.version();
  page = await browser.newPage({ viewport: { width: 1440, height: 960 } }); page.setDefaultTimeout(20000);
  page.on('pageerror', error => errors.push(clean(error)));
  await page.route('**/*', route => ['localhost', '127.0.0.1'].includes(new URL(route.request().url()).hostname) ? route.continue() : route.abort());
  await page.goto(ui + '/workspace');
  await page.getByLabel('账号', { exact: true }).fill(reader.username);
  await page.getByLabel('密码', { exact: true }).fill(reader.password);
  await button(page, '登录').click(); await page.getByRole('navigation', { name: '工作台页面' }).waitFor();
  await page.goto(ui + '/workspace/chat/' + conversation.id);
  await button(page, '评价此回答').click();
  const panel = page.getByRole('dialog', { name: '回答评价', exact: true });
  const comment = panel.getByLabel('反馈说明', { exact: true });
  await comment.waitFor();
  const firstComment = '合成私有意见：原文引用方便核对';
  await panel.getByRole('radio', { name: '有帮助', exact: true }).check(); await comment.fill(firstComment);
  let pending = page.waitForResponse(r => new URL(r.url()).pathname === '/api' + endpoint && r.request().method() === 'PUT');
  await button(panel, '提交回答反馈').click();
  const saved = await pending; assert.equal(saved.status(), 200); const firstBody = saved.request().postDataJSON();
  await until(async () => (await call(reader, 'get', endpoint)).current.version === 1, 'feedback version1');
  const repeated = await call(reader, 'put', endpoint, firstBody); assert.equal(repeated.version, 1);
  assert.equal((await call(reader, 'get', endpoint)).history.length, 1);
  assert.equal((await response(reader, 'put', endpoint, { ...firstBody, comment: '旧版本不同意见' })).status(), 409);
  note('员工保存真实反馈，完全相同的旧请求重试幂等，不同内容的旧版本返回409');

  await until(async () => (await panel.locator('.answer-feedback-state').innerText()).includes('版本 1'), 'UI current version1');
  await panel.getByRole('radio', { name: '需改进', exact: true }).check();
  await panel.getByLabel('反馈问题类型', { exact: true }).selectOption('OUTDATED');
  await comment.fill('合成私有意见：住宿标准需要复核');
  pending = page.waitForResponse(r => new URL(r.url()).pathname === '/api' + endpoint && r.request().method() === 'PUT');
  await button(panel, '提交回答反馈').click(); assert.equal((await pending).status(), 200);
  await until(async () => (await call(reader, 'get', endpoint)).current.version === 2, 'feedback edited');
  await until(async () => (await panel.locator('.answer-feedback-state').innerText()).includes('版本 2'), 'UI current version2');
  page.once('dialog', dialog => dialog.accept());
  pending = page.waitForResponse(r => new URL(r.url()).pathname === '/api' + endpoint + '/withdraw');
  await button(panel, '撤回反馈').click(); const withdrawn = await pending; assert.equal(withdrawn.status(), 200);
  const withdrawalBody = withdrawn.request().postDataJSON();
  assert.equal((await call(reader, 'post', endpoint + '/withdraw', withdrawalBody)).version, 3);
  await until(async () => (await panel.locator('.answer-feedback-state').innerText()).includes('已撤回'), 'UI withdrawn');
  await panel.getByRole('radio', { name: '有帮助', exact: true }).check(); await comment.fill('合成私有意见：修订后有帮助');
  pending = page.waitForResponse(r => new URL(r.url()).pathname === '/api' + endpoint && r.request().method() === 'PUT');
  await button(panel, '提交回答反馈').click(); assert.equal((await pending).status(), 200);
  await until(async () => (await call(reader, 'get', endpoint)).current.version === 4, 'feedback reevaluated');
  const four = await call(reader, 'get', endpoint);
  assert.deepEqual(four.history.map(item => item.version), [4, 3, 2, 1]);
  assert.equal(four.history[1].state, 'WITHDRAWN'); assert.equal(four.history[2].issue, 'OUTDATED');
  await panel.locator('.answer-feedback-history summary').click();
  await until(async () => (await panel.locator('.answer-feedback-history li').count()) === 4, 'UI four revision records');
  await screenshot('desktop-history');
  note('修改、撤回和重新评价产生独立四版本，撤回重试不重复写入，当前值与历史保持一致');

  for (const actor of [stranger, owner]) {
    for (const suffix of ['', '?before=3']) {
      const result = await response(actor, 'get', endpoint + suffix); assert.equal(result.status(), 404);
      const body = await result.text(); assert(!body.includes(firstComment) && !body.includes('合成私有意见'));
    }
  }
  const noCsrf = await reader.http.put('/api' + endpoint, { data: { conversationVersion: four.conversationVersion, version: 4, rating: 'HELPFUL', issue: 'NONE', comment: '' } });
  assert.equal(noCsrf.status(), 403);
  note('另一普通读者及管理员均不能读取他人私有反馈及历史，写入仍强制CSRF');

  const outageDraft = '服务短暂故障前未提交的本地草稿';
  await comment.fill(outageDraft);
  const outage = route => route.request().method() === 'GET'
    ? route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"isolated feedback unavailable"}' }) : route.continue();
  await page.route('**/api' + endpoint + '*', outage);
  await panel.getByText(/反馈暂不可核验，旧记录与草稿已隐藏/).waitFor({ timeout: 15000 });
  assert.equal(await panel.getByLabel('反馈说明', { exact: true }).count(), 0);
  assert.equal(await panel.locator('.answer-feedback-history li').count(), 0);
  await screenshot('503-hidden');
  await page.unroute('**/api' + endpoint + '*', outage);
  await button(panel, '重试').click();
  await until(async () => await comment.inputValue() === outageDraft, 'same-version draft restored after 503 revalidation');
  assert.equal((await call(reader, 'get', endpoint)).current.version, 4);
  note('503期间隐藏旧反馈、历史和草稿，重新核验相同版本后恢复内存草稿且没有误提交');

  const conversationEndpoint = '/api/conversations/' + conversation.id;
  const conversationOutage = route => route.request().method() === 'GET'
    ? route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"isolated conversation unavailable"}' }) : route.continue();
  await page.route('**' + conversationEndpoint, conversationOutage);
  const failedConversation = await page.waitForResponse(result => new URL(result.url()).pathname === conversationEndpoint
    && result.request().method() === 'GET' && result.status() === 503, { timeout: 15000 });
  assert.equal(failedConversation.status(), 503);
  await until(async () => !(await comment.isVisible()), 'outer conversation outage hides feedback draft', 15000);
  assert.equal(await panel.locator('.answer-feedback-history li:visible').count(), 0);
  await screenshot('conversation-503-hidden');
  await page.unroute('**' + conversationEndpoint, conversationOutage);
  await until(async () => await comment.isVisible() && await comment.inputValue() === outageDraft,
    'outer conversation recovery revalidates feedback and restores draft', 20000);
  assert.equal((await call(reader, 'get', endpoint)).current.version, 4);
  note('外层会话GET503同时隐藏反馈正文、历史与草稿，恢复会话及反馈核验后保留原内存草稿');

  const concurrent = '另一窗口提交的服务器反馈';
  await call(reader, 'put', endpoint, { conversationVersion: four.conversationVersion, version: 4, rating: 'HELPFUL', issue: 'NONE', comment: concurrent });
  await button(panel, '加载最新反馈').waitFor({ timeout: 15000 });
  assert.equal(await comment.inputValue(), outageDraft); assert(await button(panel, '提交回答反馈').isDisabled());
  await screenshot('concurrent-draft');
  page.once('dialog', dialog => dialog.dismiss());
  await button(panel, '加载最新反馈').click();
  assert.equal(await comment.inputValue(), outageDraft);
  assert(await button(panel, '提交回答反馈').isDisabled());
  page.once('dialog', dialog => dialog.accept());
  await button(panel, '加载最新反馈').click();
  await until(async () => await comment.inputValue() === concurrent, 'explicit latest feedback loaded');
  assert(!(await button(panel, '提交回答反馈').isDisabled()));
  assert.equal((await call(reader, 'get', endpoint)).history.length, 5);
  note('并发更新保留本地草稿并禁止覆盖旧版本，取消加载继续保稿，确认放弃后加载最新反馈恢复编辑');

  await button(panel, '关闭').click();
  await button(page, /切换到深色主题/).click();
  await button(page, '评价此回答').click(); await comment.waitFor();
  assert.equal(await page.locator('.zhixu-workspace').getAttribute('data-theme'), 'dark');
  await screenshot('dark-desktop');
  await page.setViewportSize({ width: 390, height: 844 });
  await page.evaluate(async () => { await document.fonts.ready; await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))); });
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
  const box = await panel.boundingBox(); assert(box && box.width <= 390);
  await screenshot('dark-mobile');
  note('深色及390px评价浮层、说明和历史均可访问且页面无横向溢出；未测实体手机');

  const currentSource = await call(owner, 'get', '/documents/' + source);
  await call(owner, 'put', '/documents/' + source + '/access', { version: currentSource.version, restricted: true, userIds: [owner.user.id] });
  await until(async () => !(await panel.isVisible()) || !(await panel.getByLabel('反馈说明', { exact: true }).count()), 'revocation hides private feedback', 15000);
  assert.equal(await page.getByText(concurrent, { exact: true }).count(), 0);
  for (const suffix of ['', '?before=3']) assert.equal((await response(reader, 'get', endpoint + suffix)).status(), 404);
  assert.equal((await response(reader, 'post', endpoint + '/withdraw', { conversationVersion: four.conversationVersion, version: 5 })).status(), 404);
  note('真实资料ACL撤权后隐藏评价、历史和草稿，当前及历史读取、撤回接口均404');
  assert.deepEqual(errors, []);
}

main().catch(async error => {
  failure = clean(error); console.log('FAIL ' + failure);
  await page?.screenshot({ path: path.join(run, 'employee-feedback-failure.png'), animations: 'disabled' }).catch(() => {});
}).finally(async () => {
  await browser?.close(); await Promise.all(contexts.map(context => context.dispose()));
  if (server) await new Promise(resolve => server.httpServer.close(resolve));
  fs.writeFileSync(path.join(root, 'docs/evidence/employee-feedback-e2e-summary.json'), JSON.stringify({
    round: 138, status: failure ? 'failed' : 'passed', checks, error: failure, browserErrors: errors,
    environment: { api, ui, database: 'isolated H2 MySQL mode', browser: 'Microsoft Edge', browserVersion },
    syntheticOnly: true, realExternalModelCalls: 0, answerProvider: 'mock fixture', formalAcceptanceAdded: 0,
    limit: 'Employee feedback development integration only; does not close TC-082 owner handling workflow or assert real model quality.',
    recordedAt: new Date().toISOString(),
  }, null, 2) + '\n');
  if (failure) process.exitCode = 1;
});
