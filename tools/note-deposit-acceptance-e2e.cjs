// node tools/note-deposit-acceptance-e2e.cjs <private .local run directory> 1|2|3
// Execute each original TC-048 case from a freshly started round139 H2 fixture.
const fs = require('node:fs'), path = require('node:path'), assert = require('node:assert/strict');
const { randomUUID, createHash } = require('node:crypto'), { pathToFileURL } = require('node:url');
const root = path.resolve(__dirname, '..'), run = path.resolve(process.argv[2] || '');
assert(run.startsWith(path.join(root, '.local') + path.sep), 'Supply the private isolated fixture directory');
const selectedCase = process.argv[3];
assert(['1', '2', '3'].includes(selectedCase), 'Choose one case: 1, 2, or 3');
const caseId = 'TC-048-0' + selectedCase;
const modules = process.env.PLAYWRIGHT_MODULE || path.join(fs.readFileSync(path.join(root, '.local/p5-current-acceptance-path.txt'), 'utf8').trim(), 'node_modules/playwright');
const { chromium, request } = require(modules), api = 'http://127.0.0.1:18102', ui = 'http://127.0.0.1:4197';
const secrets = [fs.readFileSync(path.join(run, 'bootstrap.txt'), 'utf8').trim()], contexts = [], checks = [], errors = [], connectionAttempts = [], samples = [];
let browser, page, server, failure, browserVersion, model, languageGenerations = 0;
let initialEmptyBaseline = false, diagnostics, actual;
const question = '我们公司的上海公务差旅，住宿报销上限是多少，每次报销需要提交什么凭证？请分别说明依据。';
const titles = ['上海住宿报销标准', '差旅报销凭证规则'];
const clean = value => secrets.filter(Boolean).reduce((text, secret) => text.replaceAll(secret, '[redacted]'), String(value.stack || value)).slice(0, 3500);
const note = (name, detail = {}) => { checks.push({ name, status: 'passed', ...detail }); console.log('PASS ' + name); };
const button = (scope, name) => scope.getByRole('button', { name, exact: typeof name === 'string' });
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const digest = value => createHash('sha256').update(value).digest('hex');
async function until(test, label, timeout = 15000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) { if (await test()) return; await delay(100); }
  throw new Error('Timed out: ' + label);
}
async function response(actor, method, route, data) {
  return actor.http[method]('/api' + route, { headers: actor.headers, ...(data === undefined ? {} : { data }), timeout: 120000 });
}
async function call(actor, method, route, data, expected = 200) {
  const result = await response(actor, method, route, data); assert.equal(result.status(), expected, method + ' ' + route.split('?')[0]);
  const text = await result.text(); return result.ok() && text ? JSON.parse(text) : null;
}
async function login(username, password) {
  const actor = { http: await request.newContext({ baseURL: api }), username, password }; contexts.push(actor.http);
  const token = async () => { const result = await actor.http.get('/api/auth/csrf'); assert.equal(result.status(), 200); const value = await result.json(); return { [value.headerName]: value.token }; };
  const result = await actor.http.post('/api/auth/login', { form: { username, password }, headers: await token() }); assert.equal(result.status(), 200);
  actor.headers = await token(); actor.user = await call(actor, 'get', '/auth/me'); return actor;
}
async function account(admin, username) {
  const initial = 'Init!' + randomUUID(), password = 'Use!' + randomUUID(); secrets.push(initial, password);
  await call(admin, 'post', '/admin/users', { username, password: initial, displayName: username });
  const initialActor = await login(username, initial);
  await call(initialActor, 'post', '/auth/password', { currentPassword: initial, newPassword: password });
  return login(username, password);
}
async function publish(admin, author, title, body) {
  const uploaded = await author.http.post('/api/libraries/1/documents', { headers: author.headers,
    multipart: { file: { name: title + '.md', mimeType: 'text/markdown', buffer: Buffer.from('# ' + title + '\n\n' + body) } } });
  assert.equal(uploaded.status(), 200); const { id } = await uploaded.json();
  await until(async () => (await call(author, 'get', '/documents/' + id)).parseState === 'READY', 'real synthetic document parse');
  let document = await call(author, 'get', '/documents/' + id);
  await call(author, 'post', '/documents/' + id + '/transition', { action: 'submit', version: document.version });
  document = await call(admin, 'get', '/documents/' + id);
  await call(admin, 'post', '/documents/' + id + '/transition', { action: 'approve', version: document.version });
  return call(admin, 'get', '/documents/' + id);
}
async function configure(admin) {
  const properties = Object.fromEntries(fs.readFileSync(path.join(root, '.local/answer-provider.properties'), 'utf8').split(/\r?\n/)
    .filter(line => line.startsWith('knowledge.answer.') && line.includes('='))
    .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1).trim()]));
  const baseUrl = properties['knowledge.answer.base-url'], apiKey = properties['knowledge.answer.api-key']; model = properties['knowledge.answer.model'];
  assert(baseUrl?.startsWith('https://') && apiKey && model, 'Existing approved private HTTPS model configuration required'); secrets.push(apiKey);
  const state = await call(admin, 'get', '/admin/answer-provider'); assert(state.available && !state.enabled);
  let current = await call(admin, 'put', '/admin/answer-provider', { version: state.version, baseUrl, apiKey, model, libraryIds: [1] });
  let tested;
  for (let attempt = 0; attempt < 2; attempt++) {
    if (attempt) current = await call(admin, 'get', '/admin/answer-provider');
    const result = await response(admin, 'post', '/admin/answer-provider/test', { version: current.version });
    connectionAttempts.push({ status: result.status(), recordedAt: new Date().toISOString() });
    if (result.status() === 200) { tested = await result.json(); break; }
    assert(attempt === 0 && [502, 503, 504].includes(result.status()), 'Real provider connection failed: HTTP ' + result.status());
    await delay(31000);
  }
  assert(tested?.tested); const enabled = await call(admin, 'post', '/admin/answer-provider/activation', { version: tested.version, enabled: true });
  assert(enabled.enabled); assert.deepEqual([...enabled.libraryIds].sort(), [1]);
}

const sourceId = 1, targetId = 2;
const targetName = '员工笔记沉淀库';
const reason = '需要整理合成报销制度笔记并提交独立审核';
const search = (id, query) => '/search/fulltext?' + new URLSearchParams({ mode: 'exact', libraryId: String(id), q: query });
const submissionPath = id => '/notes/' + id + '/submissions';
const documentPath = id => '/documents/' + id;
const member = (admin, library, actor, role) => call(admin, 'put', '/libraries/' + library + '/members', {
  userId: actor.user.id, role, canDownload: true,
});

async function startBrowser() {
  const frontend = path.join(root, 'frontend');
  const { preview } = await import(pathToFileURL(path.join(frontend, 'node_modules/vite/dist/node/index.js')));
  process.chdir(frontend);
  process.env.KNOWLEDGE_API_TARGET = api;
  server = await preview({ root: frontend, preview: { host: '127.0.0.1', port: 4197, strictPort: true } });
  browser = await chromium.launch({ channel: 'msedge', headless: true });
  browserVersion = browser.version();
}

async function openAs(actor, pathname, viewport = { width: 1440, height: 960 }) {
  const context = await browser.newContext({ viewport, storageState: await actor.http.storageState() });
  const browserPage = await context.newPage();
  browserPage.setDefaultTimeout(22000);
  browserPage.on('pageerror', error => errors.push(clean(error)));
  await browserPage.route('**/*', route => new URL(route.request().url()).origin === ui ? route.continue() : route.abort());
  await browserPage.goto(ui + pathname);
  return browserPage;
}

function screenshot(browserPage, label) {
  return browserPage.screenshot({ path: path.join(run, caseId + '-' + label + '.png'), animations: 'disabled' });
}

function browserResponse(browserPage, method, endpoint) {
  const result = browserPage.waitForResponse(response =>
    new URL(response.url()).pathname === '/api' + endpoint && response.request().method() === method);
  result.catch(() => {});
  return result;
}

async function createAnswer(admin, sourceAuthor, employee) {
  // 固定已知可检索的双引用输入，验收重点是回答转存之后的权限与审核。
  const searchAnchor = '制度适用问题：' + question + '\n\n';
  const first = await publish(admin, sourceAuthor, titles[0], searchAnchor + '适用于公司员工的上海公务差旅。上海住宿报销上限为人民币500元/人/天。');
  const second = await publish(admin, sourceAuthor, titles[1], searchAnchor + '适用于公司员工的上海公务差旅。申请差旅报销必须提交有效住宿发票及行程证明。');
  await configure(admin);
  const conversation = await call(employee, 'post', '/conversations/scoped', { title: '笔记沉淀正式验收', libraryIds: [sourceId] });
  const requestId = randomUUID();
  languageGenerations++;
  const generated = await call(employee, 'post', '/conversations/' + conversation.id + '/turns', {
    version: conversation.version, requestId, question,
  });
  const turn = generated.turns.at(-1);
  assert(turn && turn.engine !== 'mock-v1' && ['BUILTIN', 'PUBLISHED'].includes(turn.prompt.source),
    'Expected grounded generation: ' + JSON.stringify({ engine: turn?.engine, prompt: turn?.prompt?.source,
      strategy: turn?.strategy, sources: turn?.evidence?.length }));
  assert(/500/.test(turn.answer) && /发票/.test(turn.answer));
  const evidence = [first, second].map(({ id, version }) => [id, version]);
  assert.deepEqual(turn.evidence.map(item => [item.documentId, item.version]).sort((a, b) => a[0] - b[0]), evidence);
  assert(turn.evidence.every(item => !item.unavailable && item.location));
  samples.push({ engine: turn.engine, requestId, conversationId: conversation.id, turnId: turn.id,
    citations: turn.evidence.map(({ documentId, title, version, location }) => ({ documentId, title, version, location })) });
  note('真实上传、解析和独立审核两份合成来源，已批准LLM一次生成具有双引用的回答', { citedDocumentCount: evidence.length, engine: turn.engine });
  return { conversation: generated.conversation, turn, evidence, sources: [first, second] };
}

async function saveFromAnswer(employee, answer) {
  const { conversation, turn, evidence } = answer;
  page = await openAs(employee, '/workspace/chat/' + conversation.id);
  await button(page, '保存此回答为笔记').click();
  const dialog = page.getByRole('dialog', { name: '保存回答为笔记', exact: true });
  await button(dialog, '确认保存回答为笔记').waitFor();
  const endpoint = '/conversations/' + conversation.id + '/turns/' + turn.id + '/note';
  const pending = browserResponse(page, 'POST', endpoint);
  await button(dialog, '确认保存回答为笔记').click();
  const converted = await pending;
  assert.equal(converted.status(), 200);
  const saved = await converted.json();
  assert(saved.id && !saved.restricted && saved.origin === 'CONVERSATION');
  assert(saved.content.includes(question) && saved.content.includes(turn.answer) && saved.content.includes('## AI回答'));
  assert(!saved.content.includes('## 模拟回答'));
  const repeated = await call(employee, 'post', endpoint, { version: conversation.version });
  assert.equal(repeated.id, saved.id);
  assert.equal((await call(employee, 'get', '/notes')).filter(item => item.id === saved.id).length, 1);
  await button(dialog, '打开已保存笔记').click();
  await page.waitForURL('**/workspace/notes/' + saved.id);
  const editor = page.getByRole('region', { name: '笔记编辑器', exact: true });
  const body = editor.getByRole('textbox', { name: '正文（Markdown）', exact: true });
  await body.waitFor();
  assert.equal(await body.inputValue(), saved.content);
  const sourceDetails = page.locator('.employee-note-sources');
  assert.equal(await sourceDetails.getAttribute('open'), null);
  await sourceDetails.locator('summary').click();
  await sourceDetails.getByText('AI 生成 · ' + turn.engine, { exact: false }).waitFor();
  await button(sourceDetails, '核对笔记原引用：' + titles[0]).waitFor();
  await button(sourceDetails, '核对笔记原引用：' + titles[1]).waitFor();
  const noteOrigin = await call(employee, 'get', '/notes/' + saved.id + '/origin');
  assert.equal(noteOrigin.engine, turn.engine);
  assert.deepEqual(noteOrigin.evidence.map(item => [item.documentId, item.version]).sort((a, b) => a[0] - b[0]), evidence);
  await screenshot(page, 'saved-note');
  note('员工保存并打开个人笔记，问题、完整回答、AI来源及双引用版本均保留，重复转存只有一条笔记');
  return { ...saved, answerEndpoint: endpoint };
}

async function destination() {
  await button(page, '提交入库').click();
  const selection = page.getByRole('dialog', { name: '提交入库', exact: true });
  await selection.getByRole('combobox', { name: '目标共享库', exact: true }).selectOption(String(targetId));
  return selection;
}

async function openHistory() {
  const toggle = button(page, '入库记录');
  if (await toggle.getAttribute('aria-expanded') !== 'true') await toggle.click();
  return page.getByRole('region', { name: '入库记录', exact: true });
}

async function submitFromNote(employee, saved) {
  const selection = await destination();
  const endpoint = submissionPath(saved.id);
  const pending = browserResponse(page, 'POST', endpoint);
  await button(selection, '提交审核').click();
  const sent = await pending;
  assert.equal(sent.status(), 200);
  const receipt = await sent.json();
  assert.equal(receipt.libraryId, targetId);
  assert.equal(receipt.noteVersion, saved.version);
  assert.equal(receipt.status, 'PENDING');
  await selection.waitFor({ state: 'hidden' });
  const history = await openHistory();
  await history.getByText('待审核', { exact: true }).waitFor();
  await screenshot(page, 'pending');
  const repeated = await call(employee, 'post', endpoint, { version: saved.version, libraryId: targetId });
  assert.equal(repeated.documentId, receipt.documentId);
  assert.equal((await call(employee, 'get', endpoint)).length, 1);
  return receipt;
}

async function approveInReviewCenter(reviewer, employee, peer, saved, answer, receipt) {
  const route = documentPath(receipt.documentId);
  await until(async () => (await call(reviewer, 'get', route)).parseState === 'READY', 'submitted original was parsed');
  const before = await call(reviewer, 'get', route);
  assert.equal(before.status, 'PENDING');
  assert.equal((await response(employee, 'post', route + '/transition', { version: before.version, action: 'approve' })).status(), 403);
  assert.equal((await response(employee, 'post', route + '/transition', { version: before.version, action: 'publish' })).status(), 403);
  assert.equal((await response(peer, 'get', route)).status(), 404);
  assert.equal((await call(employee, 'get', search(targetId, '住宿报销'))).total, 0);
  const incoming = (await call(reviewer, 'get', '/reviews')).items;
  assert(incoming.some(item => item.documentId === receipt.documentId && item.state === 'PENDING' && item.submitter === employee.username));
  const reviewPage = await openAs(reviewer, '/');
  try {
    await button(reviewPage.getByRole('navigation', { name: '主导航', exact: true }), '审核中心').click();
    const row = reviewPage.locator('.review-entry').filter({ hasText: saved.title });
    await button(row, '打开审核').click();
    const sourcePanel = reviewPage.getByRole('dialog', { name: '入库来源', exact: true });
    const source = sourcePanel.getByRole('region', { name: '笔记入库来源', exact: true });
    await source.waitFor({ state: 'hidden' });
    await button(reviewPage, '核对入库来源').click();
    await source.getByText('问答笔记入库 · AI 生成', { exact: true }).waitFor();
    await source.getByText(answer.turn.engine, { exact: false }).first().waitFor();
    for (const name of titles) await button(source, name).waitFor();
    await screenshot(reviewPage, 'review-provenance');
    const provenance = await call(reviewer, 'get', route + '/note-origin');
    assert.equal(provenance.sourceBound, true);
    assert.equal(provenance.engine, answer.turn.engine);
    assert.equal(provenance.noteVersion, saved.version);
    assert.deepEqual(provenance.evidence.map(item => [item.documentId, item.version]).sort((a, b) => a[0] - b[0]), answer.evidence);
    if (selectedCase === '1') {
      const original = browserResponse(reviewPage, 'GET', documentPath(answer.sources[0].id));
      await button(source, titles[0]).click();
      assert.equal((await original).status(), 200);
      const back = button(reviewPage, '返回入库资料');
      const resume = browserResponse(reviewPage, 'GET', route);
      await back.click();
      assert.equal((await resume).status(), 200);
    } else {
      await button(sourcePanel, '关闭浮动面板').click();
      await sourcePanel.waitFor({ state: 'hidden' });
    }
    const approval = browserResponse(reviewPage, 'POST', route + '/transition');
    await button(reviewPage, '批准发布').click();
    assert.equal((await approval).status(), 200);
  } finally {
    await reviewPage.context().close();
  }
  const published = await call(peer, 'get', route);
  assert.equal(published.status, 'PUBLISHED');
  assert(/500/.test(published.content) && /发票/.test(published.content));
  assert((await call(peer, 'get', search(targetId, '住宿报销'))).items.some(item => item.id === receipt.documentId));
  await (await openHistory()).getByText('已发布', { exact: true }).waitFor();
  await screenshot(page, 'published');
  note('员工不能自审或直接发布，待审内容不对只读成员及搜索公开；独立审核人核对真实来源并通过后台发布，员工入库记录同步更新');
  return published;
}

function eventsFor(events, actor, action, id) {
  return events.filter(event => event.actor === actor.username && event.action === action && event.resourceId === String(id));
}

async function verifyAudit(admin, employee, reviewer, saved, receipt) {
  const events = await call(admin, 'get', '/admin/audit');
  const exported = {};
  for (const [actor, action, id] of [
    [employee, 'CONVERSATION_SAVED_TO_NOTE', saved.id],
    [employee, 'NOTE_SUBMITTED_TO_LIBRARY', receipt.documentId],
    [employee, 'DOCUMENT_SUBMIT', receipt.documentId],
    [reviewer, 'DOCUMENT_APPROVE', receipt.documentId],
  ]) {
    const matches = eventsFor(events, actor, action, id);
    assert.equal(matches.length, 1, 'Expected exactly one audit event for ' + action);
    exported[action] = matches[0].id;
  }
  assert(exported.DOCUMENT_APPROVE > exported.DOCUMENT_SUBMIT);
  return exported;
}

async function submitterWithoutEdit(admin, employee, saved) {
  const targetCheck = '/notes/' + saved.id + '/submission-targets?version=' + saved.version;
  const initial = (await call(employee, 'get', targetCheck)).find(item => item.id === targetId);
  assert(initial && !initial.canSubmit && !initial.canRequestEdit);
  const entry = await call(admin, 'get', '/libraries/' + targetId + '/access-entry');
  const enabled = await call(admin, 'post', '/libraries/' + targetId + '/access-entry', { version: entry.version });
  const code = enabled.code;
  assert.match(code, /^[A-Za-z0-9_-]{43}$/);
  secrets.push(code);
  const endpoint = submissionPath(saved.id);
  const payload = { version: saved.version, libraryId: targetId };
  assert.equal((await response(employee, 'post', endpoint, payload)).status(), 403);
  assert.deepEqual(await call(employee, 'get', endpoint), []);
  assert.deepEqual(await call(admin, 'get', '/libraries/' + targetId + '/documents'), []);
  const option = (await call(employee, 'get', targetCheck)).find(item => item.id === targetId);
  assert(option && !option.canSubmit && option.canRequestEdit);
  const selection = await destination();
  const submit = button(selection, '提交审核');
  assert(!(await submit.isVisible()) || await submit.isDisabled());
  await button(selection, '申请临时编辑权限').click();
  const application = page.getByRole('dialog', { name: '申请临时访问', exact: true });
  await application.getByLabel('访问码', { exact: true }).fill(code);
  await button(application, '核对访问码').click();
  await application.getByText(targetName, { exact: true }).waitFor();
  assert(await application.getByRole('checkbox', { name: '编辑（必选）', exact: true }).isChecked());
  await application.getByLabel('申请理由').fill(reason);
  const posting = browserResponse(page, 'POST', '/access-requests');
  await button(application, '提交申请').click();
  const submitted = await posting;
  assert.equal(submitted.status(), 200);
  const access = await submitted.json();
  assert.equal(access.libraryId, targetId);
  assert.equal(access.state, 'PENDING');
  assert.deepEqual(access.requestedPermissions, ['READ', 'EDIT']);
  await application.waitFor({ state: 'hidden' });
  await selection.getByText(/编辑权限申请已提交/).waitFor();
  await screenshot(page, 'access-pending');
  assert.equal((await response(employee, 'post', endpoint, payload)).status(), 403);
  assert.deepEqual(await call(employee, 'get', endpoint), []);
  assert.deepEqual(await call(admin, 'get', '/libraries/' + targetId + '/documents'), []);
  const beforeAccess = await call(admin, 'get', '/admin/audit');
  assert.equal(eventsFor(beforeAccess, employee, 'ACCESS_REQUEST_SUBMITTED', access.id).length, 1);
  assert(!beforeAccess.some(event => event.actor === employee.username && event.action === 'NOTE_SUBMITTED_TO_LIBRARY'));
  const approved = await call(admin, 'post', '/access-requests/' + access.id + '/approve', {
    version: access.version, permissions: ['READ', 'EDIT'], durationDays: 1, comment: '合成笔记录入专项',
  });
  assert.equal(approved.state, 'APPROVED');
  assert((await call(employee, 'get', targetCheck)).some(item => item.id === targetId && item.canSubmit && !item.canRequestEdit));
  await until(() => submit.isEnabled().catch(() => false), 'browser enables submission after temporary grant');
  assert.equal((await call(employee, 'get', '/notes/' + saved.id)).content, saved.content);
  const withdrawn = await call(admin, 'post', '/access-requests/' + access.id + '/revoke', {
    version: approved.version, comment: '隔离验收结束',
  });
  assert.equal(withdrawn.state, 'REVOKED');
  assert(!(await call(employee, 'get', targetCheck)).some(item => item.id === targetId && item.canSubmit));
  const latestAudit = await call(admin, 'get', '/admin/audit');
  for (const action of ['ACCESS_REQUEST_APPROVED', 'ACCESS_REQUEST_REVOKED'])
    assert.equal(eventsFor(latestAudit, admin, action, access.id).length, 1);
  note('只读员工的直接收录和待批期间提交均拒绝，无目标资料；开放访问码后从笔记页申请临时编辑，单独审批才授予编辑，结束后已撤回临时授权');
  return { requestId: access.id, retainedNote: saved.id };
}

async function verifyRevocation(admin, employee, peer, targetOnly, saved, answer, receipt, published) {
  const route = documentPath(receipt.documentId);
  const notes = '/notes/' + saved.id;
  const attachment = await response(employee, 'post', route + '/download');
  assert.equal(attachment.status(), 200);
  const original = await attachment.body();
  assert(original.toString('utf8').includes(answer.turn.answer));
  await call(employee, 'put', '/search/favorites/' + receipt.documentId, undefined, 204);
  for (const suffix of ['', '/versions', '/note-origin']) assert.equal((await response(targetOnly, 'get', route + suffix)).status(), 404);
  assert(!(await call(targetOnly, 'get', '/libraries/' + targetId + '/documents')).some(item => item.id === receipt.documentId));
  assert.equal((await call(targetOnly, 'get', search(targetId, '住宿报销'))).total, 0);
  const before = await call(admin, 'get', '/admin/round139/note/' + saved.id);
  assert.equal(before.contentSha256, digest(saved.content));
  assert.equal(before.titleSha256, digest(saved.title));
  const openDocument = await openAs(employee, '/workspace/documents/' + receipt.documentId);
  try {
    await openDocument.locator('.source-viewer').waitFor();
    await call(admin, 'delete', '/libraries/' + sourceId + '/members/' + employee.user.id);
    assert((await call(employee, 'get', '/libraries')).some(item => item.id === targetId && item.permissions.includes('EDIT')));
    assert.equal((await response(employee, 'get', documentPath(answer.sources[1].id))).status(), 404);
    await page.getByText('笔记来源受限，正文和历史当前不可访问。', { exact: true }).waitFor({ timeout: 16000 });
    assert.equal(await page.getByRole('textbox', { name: '正文（Markdown）', exact: true }).count(), 0);
    assert.equal(await page.locator('.employee-note-sources').count(), 0);
    await openDocument.locator('.source-viewer').waitFor({ state: 'hidden', timeout: 16000 });
    await screenshot(page, 'note-after-revoke');
    await screenshot(openDocument, 'document-after-revoke');
    const restricted = await call(employee, 'get', notes);
    assert(restricted.restricted && restricted.title === '来源受限笔记' && restricted.content === '');
    assert.equal(restricted.version, saved.version);
    for (const suffix of ['/origin', '/history', '/history/0', '/submissions', '/export?version=' + saved.version]) {
      const blocked = await response(employee, 'get', notes + suffix);
      assert.equal(blocked.status(), 404);
      assert(!(await blocked.text()).includes(answer.turn.answer));
    }
    for (const suffix of ['', '/versions', '/note-origin']) {
      const blocked = await response(employee, 'get', route + suffix);
      assert.equal(blocked.status(), 404);
      assert(!(await blocked.text()).includes(answer.turn.answer));
    }
    assert.equal((await response(employee, 'post', route + '/download')).status(), 404);
    assert.equal((await response(employee, 'put', notes, { title: '撤权后改写', content: '拒绝写入', version: saved.version })).status(), 404);
    assert.equal((await response(employee, 'post', submissionPath(saved.id), { version: saved.version, libraryId: targetId })).status(), 404);
    assert(!(await call(employee, 'get', '/search/favorites')).some(item => item.documentId === receipt.documentId));
    assert(!(await call(employee, 'get', '/libraries/' + targetId + '/documents')).some(item => item.id === receipt.documentId));
    assert.equal((await call(employee, 'get', search(targetId, '住宿报销'))).total, 0);
    const retainedForPeer = await call(peer, 'get', route);
    assert.equal(retainedForPeer.version, published.version);
    assert.equal(retainedForPeer.content, published.content);
    const after = await call(admin, 'get', '/admin/round139/note/' + saved.id);
    assert.deepEqual(after, before);
    const memberAudit = eventsFor(await call(admin, 'get', '/admin/audit'), admin, 'MEMBER_REVOKED', sourceId);
    assert.equal(memberAudit.length, 1);
    await member(admin, sourceId, employee, 'READER');
    assert.equal((await call(employee, 'get', notes)).content, saved.content);
    assert.equal((await call(employee, 'get', route)).content, published.content);
    const doc = await call(admin, 'get', documentPath(answer.sources[1].id));
    await call(admin, 'put', documentPath(doc.id) + '/access', {
      version: doc.version, restricted: true, userIds: [admin.user.id, peer.user.id],
    });
    assert.equal((await response(employee, 'get', documentPath(doc.id))).status(), 404);
    assert((await call(employee, 'get', notes)).restricted);
    assert.equal((await response(employee, 'get', route + '/note-origin')).status(), 404);
    assert.deepEqual(await call(admin, 'get', '/admin/round139/note/' + saved.id), before);
    note('源库成员撤权与单份来源文档ACL变更均拒绝派生访问；目标库编辑权仍在，原笔记指纹未改，来源成员撤权期间仍有权限的读者可读入库资料');
    return { before, after, independentlyAuthorizedPeer: true, memberAuditId: memberAudit[0].id, publishedBytes: original.length };
  } finally {
    await openDocument.context().close();
  }
}

async function main() {
  const admin = await login('round139_admin', secrets[0]);
  const initial = await call(admin, 'get', '/admin/round139/baseline');
  assert.equal(initial.schema, 87);
  for (const key of ['libraries', 'documents', 'conversations', 'turns']) assert.equal(initial[key], 0, 'Fresh isolated baseline required');
  initialEmptyBaseline = true;
  const sourceAccount = await account(admin, 'SourceAuthor');
  const submitter = await account(admin, 'U_A');
  const approver = await account(admin, 'K_A');
  const otherReader = await account(admin, 'U_B');
  const targetReader = await account(admin, 'TargetOnly');
  assert.equal((await call(admin, 'post', '/libraries', { name: '合成差旅制度库', description: '双引用合成来源' })).id, sourceId);
  assert.equal((await call(admin, 'post', '/libraries', { name: targetName, description: '要求独立审核的目标库' })).id, targetId);
  await member(admin, sourceId, sourceAccount, 'EDITOR');
  for (const actor of [submitter, approver, otherReader]) await member(admin, sourceId, actor, 'READER');
  await member(admin, targetId, submitter, selectedCase === '2' ? 'READER' : 'EDITOR');
  await member(admin, targetId, approver, 'REVIEWER');
  await member(admin, targetId, otherReader, 'READER');
  await member(admin, targetId, targetReader, 'READER');
  const answer = await createAnswer(admin, sourceAccount, submitter);
  await startBrowser();
  const saved = await saveFromAnswer(submitter, answer);
  if (selectedCase === '2') {
    diagnostics = await submitterWithoutEdit(admin, submitter, saved);
    actual = '仅有目标库阅读权时直接提交收录返回403，未创建资料；启用申请入口后从笔记页申请临时编辑，等待审批期间仍不可收录，批准后可选送审并在撤销授权后恢复只读。';
  } else {
    const receipt = await submitFromNote(submitter, saved);
    const published = await approveInReviewCenter(approver, submitter, otherReader, saved, answer, receipt);
    const audit = await verifyAudit(admin, submitter, approver, saved, receipt);
    diagnostics = { noteId: saved.id, documentId: receipt.documentId, audit };
    if (selectedCase === '1') {
      await call(submitter, 'put', '/notes/' + saved.id, {
        title: saved.title, content: saved.content + '\n\n合成笔记私有后续修改', version: saved.version,
      });
      const current = await call(otherReader, 'get', documentPath(receipt.documentId));
      assert.equal(current.content, published.content);
      assert.equal((await call(submitter, 'get', submissionPath(saved.id))).length, 1);
      await page.setViewportSize({ width: 390, height: 844 });
      await (await openHistory()).getByText('已发布', { exact: true }).scrollIntoViewIfNeeded();
      assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
      await screenshot(page, 'mobile-history');
      actual = '双引用真实回答转存保留问题全文、完整回答、AI来源和逐条引用版本，重复保存与同版本送审不重复。待审资料独立审核发布，员工查看状态、审计逐条一致，后续笔记编辑不覆盖已发布快照。';
    } else {
      diagnostics.revocation = await verifyRevocation(admin, submitter, otherReader, targetReader, saved, answer, receipt, published);
      actual = '已入库资料仍受双来源约束。来源成员撤权和单文档ACL变更后，原笔记正文、引用、历史、导出和入库记录隐藏，派生文件详情、来源、版本、下载、列表、搜索及收藏受限。目标库权限未被撤销，原笔记指纹保持。';
    }
  }
  const from = new Date(Date.now() - 3600000).toISOString();
  const untilTime = new Date(Date.now() + 60000).toISOString();
  const ledger = await call(admin, 'get', '/admin/model-usage?' + new URLSearchParams({ from, until: untilTime, size: '50' }));
  const generations = ledger.items.filter(row => row.stage === 'GENERATION' && row.state === 'SUCCEEDED' && !row.simulated);
  assert.equal(languageGenerations, 1);
  assert.equal(generations.length, 1);
  assert.equal(generations[0].engine, answer.turn.engine);
  diagnostics.generation = { engine: generations[0].engine, state: generations[0].state };
  assert.deepEqual(errors, []);
  note(caseId + ' 原始场景通过，已核对后台状态、审计及真实生成台账');
}

main().catch(async error => {
  failure = clean(error);
  console.log('FAIL ' + failure);
  if (page) await screenshot(page, 'failure').catch(() => {});
}).finally(async () => {
  await browser?.close();
  await Promise.allSettled(contexts.map(actor => actor.dispose()));
  if (server) await new Promise(resolve => server.httpServer.close(resolve));
  fs.mkdirSync(path.join(root, 'docs/evidence'), { recursive: true });
  const status = failure ? 'failed' : 'passed';
  fs.writeFileSync(path.join(root, 'docs/evidence/note-deposit-acceptance-' + selectedCase + '-summary.json'), JSON.stringify({
    round: 141, status, case: { id: caseId, status, actual }, recordedAt: new Date().toISOString(),
    checks, error: failure, browserErrors: errors,
    environment: { api, ui, database: 'isolated H2 MySQL mode', schema: 87, browser: 'Microsoft Edge', browserVersion, initialEmptyBaseline },
    syntheticOnly: true, realLanguageModel: true, languageModel: model, languageGenerations, connectionAttempts, samples, diagnostics,
    limits: ['Source data synthesized for isolated H2 and independently published before each scenario',
      'Known lexical match in the fixture isolates note submission from query-planning variability',
      'Approved language model tested within synthetic source scope, with one question generation per case',
      'The 390px browser viewport does not represent a physical phone'],
  }, null, 2) + '\n');
  if (failure) process.exitCode = 1;
});
