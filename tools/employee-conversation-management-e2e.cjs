// Development integration only. Uses real HTTP, uploads and authorization; generation is mock.
// node tools/employee-conversation-management-e2e.cjs <private .local run directory>
const fs = require('node:fs'), path = require('node:path'), assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto'), { pathToFileURL } = require('node:url');
const root = path.resolve(__dirname, '..');
assert(process.argv[2], 'Supply an isolated private fixture directory');
const run = path.resolve(process.argv[2]);
assert(run.startsWith(path.join(root, '.local') + path.sep), 'Fixture directory must remain inside .local');
const modules = process.env.PLAYWRIGHT_MODULE || path.join(fs.readFileSync(path.join(root, '.local/p5-current-acceptance-path.txt'), 'utf8').trim(), 'node_modules/playwright');
const { chromium, request } = require(modules), api = 'http://127.0.0.1:18102', ui = 'http://127.0.0.1:4197';
const secrets = [fs.readFileSync(path.join(run, 'bootstrap.txt'), 'utf8').trim()], clients = [], checks = [], errors = [];
const draft = '还没发送的办公问题-' + randomUUID();
let browser, page, server, failure, browserVersion;
const button = (scope, name) => scope.getByRole('button', { name, exact: typeof name === 'string' });
const clean = value => secrets.filter(Boolean).reduce((text, secret) => text.replaceAll(secret, '[redacted]'), String(value.stack || value)).slice(0, 3500);
const note = (name, detail = {}) => { checks.push({ name, status: 'passed', ...detail }); console.log('PASS ' + name); };
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
async function until(test, label, timeout = 15000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) { if (await test()) return; await pause(100); }
  throw new Error('Timed out: ' + label);
}
async function response(actor, method, endpoint, data) {
  return actor.http[method]('/api' + endpoint, { headers: actor.headers, ...(data === undefined ? {} : { data }) });
}
async function call(actor, method, endpoint, data, expected = 200) {
  const result = await response(actor, method, endpoint, data);
  assert.equal(result.status(), expected, method + ' ' + endpoint.split('?')[0]);
  const text = await result.text(); return result.ok() && text ? JSON.parse(text) : null;
}
async function login(username, password) {
  const http = await request.newContext({ baseURL: api }); clients.push(http);
  const csrf = async () => { const result = await http.get('/api/auth/csrf'); assert.equal(result.status(), 200); const token = await result.json(); return { [token.headerName]: token.token }; };
  const result = await http.post('/api/auth/login', { form: { username, password }, headers: await csrf() }); assert.equal(result.status(), 200);
  const actor = { http, username, password, headers: await csrf() }; actor.user = await call(actor, 'get', '/auth/me'); return actor;
}
async function account(admin, name) {
  const initial = 'Init!' + randomUUID(), password = 'Use!' + randomUUID(), username = 'conversation_' + name;
  secrets.push(initial, password); await call(admin, 'post', '/admin/users', { username, password: initial, displayName: username });
  const actor = await login(username, initial); await call(actor, 'post', '/auth/password', { currentPassword: initial, newPassword: password }); return login(username, password);
}
async function publish(admin, author, library, filename, body) {
  const uploaded = await author.http.post('/api/libraries/' + library + '/documents', {
    headers: author.headers, multipart: { file: { name: filename, mimeType: 'text/markdown', buffer: Buffer.from(body) } },
  });
  assert.equal(uploaded.status(), 200); const { id } = await uploaded.json();
  await until(async () => (await call(author, 'get', '/documents/' + id)).parseState === 'READY', 'real parser');
  let source = await call(author, 'get', '/documents/' + id);
  await call(author, 'post', '/documents/' + id + '/transition', { version: source.version, action: 'submit' });
  source = await call(admin, 'get', '/documents/' + id);
  await call(admin, 'post', '/documents/' + id + '/transition', { version: source.version, action: 'approve' });
  return call(admin, 'get', '/documents/' + id);
}
async function generated(actor, conversation, question) {
  return call(actor, 'post', '/conversations/' + conversation.id + '/turns', { version: conversation.version, requestId: randomUUID(), question });
}
async function screenshot(label) {
  await page.screenshot({ path: path.join(run, 'conversation-management-' + label + '.png'), animations: 'disabled' });
}
function management() { return page.getByRole('dialog', { name: '会话管理', exact: true }); }
async function openManagement(title) {
  if (await button(page, '打开会话历史').isVisible()) await button(page, '打开会话历史').click();
  await button(page, '会话操作：' + title).click();
  const panel = management(); await button(panel, '重命名').waitFor(); return panel;
}
async function closeManagement() {
  const panel = management();
  await panel.getByText('正在处理会话操作…', { exact: true }).waitFor({ state: 'hidden' });
  await button(panel, '关闭').click(); await panel.waitFor({ state: 'hidden' });
}
async function download(panel, label) {
  const pending = page.waitForEvent('download'); await button(panel, '导出 Markdown').click();
  const file = await pending; assert.equal(await file.failure(), null);
  const target = path.join(run, label + '.md'); await file.saveAs(target); return fs.readFileSync(target, 'utf8');
}

async function main() {
  const admin = await login('round136_admin', secrets[0]);
  assert.deepEqual(await call(admin, 'get', '/libraries'), [], 'Use a newly started isolated fixture');
  const author = await account(admin, 'author'), reader = await account(admin, 'reader'), stranger = await account(admin, 'stranger');
  const library = await call(admin, 'post', '/libraries', { name: '员工会话管理合成库', description: 'Only synthetic development data' }); assert.equal(library.id, 1);
  await call(admin, 'put', '/libraries/' + library.id + '/members', { userId: author.user.id, role: 'EDITOR' });
  for (const actor of [reader, stranger]) await call(admin, 'put', '/libraries/' + library.id + '/members', { userId: actor.user.id, role: 'READER', canDownload: false });
  const source = await publish(admin, author, library.id, '差旅报销管理验收.md', '# 差旅报销\n\n上海住宿上限500元每天。\n\n住宿发票须在差旅报销时提交。');
  let conversation = await call(reader, 'post', '/conversations/scoped', { title: '待整理会话', libraryIds: [library.id] });
  let detail = await generated(reader, conversation, '差旅报销'); conversation = detail.conversation;
  detail = await generated(reader, conversation, '住宿发票'); conversation = detail.conversation;
  assert.equal(detail.turns.length, 2); assert(detail.turns.every(turn => turn.engine === 'mock-v1' && turn.evidence.some(item => item.documentId === source.id)));
  const firstTurn = detail.turns[0], feedbackEndpoint = '/conversations/' + conversation.id + '/turns/' + firstTurn.id + '/feedback';
  const feedback = await call(reader, 'get', feedbackEndpoint);
  await call(reader, 'put', feedbackEndpoint, { conversationVersion: feedback.conversationVersion, version: feedback.current.version, rating: 'HELPFUL', issue: 'NONE', comment: '合成会话删除关联评价' });
  const keep = await call(reader, 'post', '/conversations/scoped', { title: '保持不变的另一会话', libraryIds: [library.id] });
  note('空隔离库、真实上传/解析/独立审核，mock生成两轮真实授权引用并保存评价；另保留独立会话');

  const frontend = path.join(root, 'frontend'), { preview } = await import(pathToFileURL(path.join(frontend, 'node_modules/vite/dist/node/index.js')));
  process.chdir(frontend); process.env.KNOWLEDGE_API_TARGET = api;
  server = await preview({ root: frontend, preview: { host: '127.0.0.1', port: 4197, strictPort: true } });
  browser = await chromium.launch({ channel: 'msedge', headless: true }); browserVersion = browser.version();
  page = await browser.newPage({ viewport: { width: 1440, height: 960 } }); page.setDefaultTimeout(22000);
  page.on('pageerror', error => errors.push(clean(error)));
  await page.route('**/*', route => ['127.0.0.1', 'localhost'].includes(new URL(route.request().url()).hostname) ? route.continue() : route.abort());
  await page.goto(ui + '/workspace'); await page.getByLabel('账号', { exact: true }).fill(reader.username); await page.getByLabel('密码', { exact: true }).fill(reader.password);
  await button(page, '登录').click(); await page.getByRole('navigation', { name: '工作台页面' }).waitFor();
  await page.goto(ui + '/workspace/chat/' + conversation.id);
  const composer = page.getByRole('textbox', { name: '继续追问', exact: true }); await composer.fill(draft);
  let panel = await openManagement(conversation.title); await button(panel, '重命名').click();
  const name = () => management().getByLabel('会话名称', { exact: true });
  await name().fill('尚未保存的名称草稿'); page.once('dialog', dialog => dialog.dismiss()); await button(panel, '关闭').click();
  assert.equal(await name().inputValue(), '尚未保存的名称草稿');
  const renameDraft = '网络恢复后仍保留的名称'; await name().fill(renameDraft);
  const outage = route => route.request().method() === 'GET'
    ? route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"isolated management unavailable"}' }) : route.continue();
  const routePattern = '**/api/conversations/' + conversation.id;
  await page.route(routePattern, outage);
  await panel.getByText(/会话暂不可核验，旧内容已隐藏/).waitFor({ timeout: 15000 });
  assert.equal(await panel.getByLabel('会话名称', { exact: true }).count(), 0);
  await screenshot('temporary-unavailable'); await page.unroute(routePattern, outage); await button(panel, '重试').click();
  await until(async () => await name().inputValue() === renameDraft, 'rename draft restored after current revalidation');
  let current = (await call(reader, 'get', '/conversations/' + conversation.id)).conversation;
  await call(reader, 'put', '/conversations/' + conversation.id, { version: current.version, title: '另一窗口修改的名称', state: current.state });
  await button(panel, '加载最新会话').waitFor({ timeout: 15000 }); assert.equal(await name().inputValue(), renameDraft);
  assert(await button(panel, '保存名称').isDisabled());
  page.once('dialog', dialog => dialog.dismiss()); await button(panel, '加载最新会话').click(); assert.equal(await name().inputValue(), renameDraft);
  page.once('dialog', dialog => dialog.accept()); await button(panel, '加载最新会话').click(); await button(panel, '重命名').waitFor();
  await button(panel, '重命名').click(); assert.equal(await name().inputValue(), '另一窗口修改的名称'); await name().fill('整理后的会话');
  let saved = page.waitForResponse(response => new URL(response.url()).pathname === '/api/conversations/' + conversation.id && response.request().method() === 'PUT');
  await button(panel, '保存名称').click(); assert.equal((await saved).status(), 200); await button(panel, '重命名').waitFor();
  await closeManagement(); assert.equal(await composer.inputValue(), draft);
  note('侧栏菜单真实重命名；关闭取消、503恢复、多窗口冲突均保留名称草稿，明确放弃后加载，未发送问题草稿保持');

  panel = await openManagement('整理后的会话'); saved = page.waitForResponse(response => new URL(response.url()).pathname === '/api/conversations/' + conversation.id && response.request().method() === 'PUT');
  await button(panel, '归档会话').click(); assert.equal((await saved).status(), 200); await button(panel, '恢复会话').waitFor();
  await closeManagement(); await page.getByText('此会话已归档，仅供查看。', { exact: true }).waitFor(); assert.equal(await composer.count(), 0);
  panel = await openManagement('整理后的会话'); await button(panel, '恢复会话').click(); await button(panel, '归档会话').waitFor();
  await closeManagement(); await composer.waitFor(); assert.equal(await composer.inputValue(), draft);
  panel = await openManagement('整理后的会话');
  const exported = await download(panel, 'saved-two-turns');
  assert.equal((exported.match(/## 问题/g) || []).length, 2);
  for (const turn of detail.turns) { assert(exported.includes(turn.question)); assert(exported.includes(turn.createdAt)); assert(exported.includes('/#citation=' + conversation.id + '/' + turn.id + '/')); }
  assert(!exported.includes(draft)); assert(exported.includes('版本：') && exported.includes('原文位置：'));
  await screenshot('desktop-menu'); await closeManagement();
  note('归档只读/恢复均真实写入且保留追问草稿；浏览器MD下载含两轮时间、来源版本和登录后原文链接，不含未发草稿');

  current = (await call(reader, 'get', '/conversations/' + conversation.id)).conversation;
  for (const actor of [stranger, admin]) {
    assert.equal((await response(actor, 'get', '/conversations/' + conversation.id)).status(), 404);
    assert.equal((await response(actor, 'put', '/conversations/' + conversation.id, { version: current.version, title: 'Forbidden', state: 'ARCHIVED' })).status(), 404);
    assert.equal((await response(actor, 'get', '/conversations/' + conversation.id + '/export?version=' + current.version)).status(), 404);
    assert.equal((await response(actor, 'delete', '/conversations/' + conversation.id)).status(), 404);
  }
  assert.equal((await response(reader, 'get', feedbackEndpoint)).status(), 200);
  note('另一读者及管理员均不能查看、管理、导出或删除员工私有会话，所有者评价仍可读');

  const activeRecord = route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify([{ id: 999991, requestKey: randomUUID(), state: 'GENERATING', turnId: null, reason: null }]) });
  const generationsPattern = '**/api/conversations/' + conversation.id + '/generations';
  await page.route(generationsPattern, activeRecord); panel = await openManagement('整理后的会话');
  await panel.getByText(/回答尚在生成或等待确认/).waitFor();
  for (const label of ['重命名', '归档会话', '导出 Markdown', '删除会话']) assert(await button(panel, label).isDisabled());
  await closeManagement(); await page.unroute(generationsPattern, activeRecord);
  note('UI协议夹具仅模拟活动生成记录，验证管理控件禁用；不将其当成后端真实并发生成测试');

  await button(page, /切换到深色主题/).click(); await page.setViewportSize({ width: 390, height: 844 });
  panel = await openManagement('整理后的会话'); assert.equal(await page.locator('.zhixu-workspace').getAttribute('data-theme'), 'dark');
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
  let box = await panel.boundingBox(); assert(box && box.width <= 390 && box.height < 824 && box.y > 0);
  await screenshot('dark-mobile'); await closeManagement();
  // A management dialog launched from the mobile drawer returns there; close the drawer before interacting with the conversation.
  const drawer = page.getByRole('dialog', { name: '工作台导航', exact: true });
  if (await drawer.isVisible()) await button(drawer, '关闭').click();
  await page.setViewportSize({ width: 1440, height: 960 });
  panel = await openManagement('整理后的会话'); await button(panel, '删除会话').click();
  await panel.getByText('此会话还有未发送的内容，确认删除会一并清除。', { exact: true }).waitFor();
  await button(panel, '取消删除').click(); assert.equal((await call(reader, 'get', '/conversations/' + conversation.id)).turns.length, 2);
  await button(panel, '删除会话').click(); const deleted = page.waitForResponse(response => new URL(response.url()).pathname === '/api/conversations/' + conversation.id && response.request().method() === 'DELETE');
  await button(panel, '确认删除').click(); assert.equal((await deleted).status(), 204); await panel.waitFor({ state: 'hidden' });
  for (const endpoint of ['/conversations/' + conversation.id, feedbackEndpoint, '/conversations/' + conversation.id + '/turns/' + firstTurn.id + '/citations/0']) {
    assert.equal((await response(reader, 'get', endpoint)).status(), 404);
  }
  assert((await call(reader, 'get', '/conversations')).some(item => item.id === keep.id));
  assert.equal(await page.getByText(draft, { exact: true }).count(), 0);
  note('深色390px菜单不溢出；删除单独确认且提示未发内容，取消不删除，确认后会话/引用/评价接口404且另一会话保持');

  const exportCanary = 'PRIVATE_EXPORT_CANARY_' + randomUUID();
  const revokeSource = await publish(admin, author, library.id, '撤权专用档案.md', '# 撤权专用档案\n\n这份撤权专用档案的安全标记是 ' + exportCanary + '。');
  let revokeConversation = await call(reader, 'post', '/conversations/scoped', { title: '撤权导出核对', libraryIds: [library.id] });
  const revokeDetail = await generated(reader, revokeConversation, '撤权专用档案'); revokeConversation = revokeDetail.conversation;
  assert(revokeDetail.turns[0].evidence.some(item => item.documentId === revokeSource.id));
  await call(admin, 'put', '/documents/' + revokeSource.id + '/access', { version: revokeSource.version, restricted: true, userIds: [admin.user.id] });
  const revoked = await response(reader, 'get', '/conversations/' + revokeConversation.id + '/export?version=' + revokeConversation.version);
  assert.equal(revoked.status(), 200); const redacted = await revoked.text();
  assert(!redacted.includes(exportCanary) && !redacted.includes('/#citation=' + revokeConversation.id + '/') && !redacted.includes('来源：' + revokeSource.title));
  assert(redacted.includes(revokeDetail.turns[0].question), 'The owner question remains their own content even when it mentions the former source title');
  assert(redacted.includes('已隐藏') || redacted.includes('不可用'));
  const readableTitle = await call(reader, 'get', '/conversations/' + revokeConversation.id); assert.equal(readableTitle.conversation.title, '撤权导出核对');
  assert.equal((await response(reader, 'get', '/conversations/' + revokeConversation.id + '/turns/' + revokeDetail.turns[0].id + '/citations/0')).status(), 404);
  note('另一来源真实ACL撤权后，scoped会话仍保留本人标题/问题，导出隐藏旧答复/摘录/链接且引用404');

  const issued = await call(reader, 'post', '/api-credentials', { name: '会话治理合成凭据', scopes: ['KNOWLEDGE_ASK'], libraryIds: [library.id], expiresAt: new Date(Date.now() + 3600000).toISOString() });
  secrets.push(issued.secret);
  const apiCreated = await reader.http.post('/api/open/v1/libraries/' + library.id + '/conversations', { headers: { Authorization: 'Bearer ' + issued.secret, 'Idempotency-Key': randomUUID() }, data: { title: 'API托管治理样本' } });
  assert.equal(apiCreated.status(), 200); const apiConversation = (await apiCreated.json()).data; assert(apiConversation.apiManaged);
  await page.goto(ui + '/workspace/chat/' + apiConversation.id); await page.getByText('此会话由 API 管理，仅供查看。', { exact: true }).waitFor();
  assert.equal(await page.getByRole('textbox', { name: '继续追问', exact: true }).count(), 0);
  panel = await openManagement('API托管治理样本'); for (const label of ['重命名', '归档会话', '导出 Markdown', '删除会话']) assert(!(await button(panel, label).isDisabled()));
  await button(panel, '重命名').click(); await name().fill('API会话已整理'); await button(panel, '保存名称').click(); await button(panel, '重命名').waitFor();
  assert.equal((await call(reader, 'get', '/conversations/' + apiConversation.id)).conversation.title, 'API会话已整理');
  await closeManagement(); await call(reader, 'post', '/api-credentials/' + issued.credential.id + '/revoke', { version: issued.credential.version });
  note('真实Bearer创建的API托管会话在员工端禁止提问但允许所有者整理，真实重命名成功；专项凭据已撤销');
  assert.deepEqual(errors, []);
}

main().catch(async error => {
  failure = clean(error); console.log('FAIL ' + failure);
  await page?.screenshot({ path: path.join(run, 'conversation-management-failure.png'), animations: 'disabled' }).catch(() => {});
}).finally(async () => {
  await browser?.close(); await Promise.allSettled(clients.map(client => client.dispose()));
  if (server) await new Promise(resolve => server.httpServer.close(resolve));
  fs.mkdirSync(path.join(root, 'docs/evidence'), { recursive: true });
  fs.writeFileSync(path.join(root, 'docs/evidence/employee-conversation-management-e2e-summary.json'), JSON.stringify({
    round: 139, status: failure ? 'failed' : 'passed', recordedAt: new Date().toISOString(), checks, error: failure,
    browserErrors: errors, environment: { api, ui, database: 'isolated H2 MySQL mode', browser: 'Microsoft Edge', browserVersion },
    syntheticOnly: true, answerProvider: 'mock fixture', realExternalModelCalls: 0, formalAcceptanceAdded: 0,
    limits: ['UI generation blocking is a route protocol fixture; backend concurrency has separate tests',
      'Development integration only, not full TC-040 formal acceptance', '390px viewport is not a physical phone'],
  }, null, 2) + '\n');
  if (failure) process.exitCode = 1;
});
