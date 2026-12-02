// Development integration using one real approved LLM answer and synthetic same-library sources.
// Does not close the full TC-048 workflow or claim cross-library conversion support.
// node tools/employee-answer-note-e2e.cjs <private .local run directory>
const fs = require('node:fs'), path = require('node:path'), assert = require('node:assert/strict');
const { randomUUID, createHash } = require('node:crypto'), { pathToFileURL } = require('node:url');
const root = path.resolve(__dirname, '..'), run = path.resolve(process.argv[2] || '');
assert(run.startsWith(path.join(root, '.local') + path.sep), 'Supply the private isolated fixture directory');
const modules = process.env.PLAYWRIGHT_MODULE || path.join(fs.readFileSync(path.join(root, '.local/p5-current-acceptance-path.txt'), 'utf8').trim(), 'node_modules/playwright');
const { chromium, request } = require(modules), api = 'http://127.0.0.1:18102', ui = 'http://127.0.0.1:4197';
const secrets = [fs.readFileSync(path.join(run, 'bootstrap.txt'), 'utf8').trim()], contexts = [], checks = [], errors = [], connectionAttempts = [], samples = [];
let browser, page, context, server, failure, browserVersion, model, languageGenerations = 0, diagnostics, initialEmptyBaseline = false;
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
  let current = await call(admin, 'put', '/admin/answer-provider', { version: state.version, baseUrl, apiKey, model, libraryIds: [1, 2] });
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
  assert(enabled.enabled); assert.deepEqual([...enabled.libraryIds].sort(), [1, 2]);
}
async function screenshot(label) { await page.screenshot({ path: path.join(run, 'employee-answer-note-' + label + '.png'), animations: 'disabled' }); }
async function main() {
  const admin = await login('round139_admin', secrets[0]), initial = await call(admin, 'get', '/admin/round139/baseline');
  assert.equal(initial.schema, 87); for (const key of ['libraries', 'documents', 'conversations', 'turns']) assert.equal(initial[key], 0, 'Fresh initial fixture required');
  initialEmptyBaseline = true;
  const author = await account(admin, 'answer_note_author'), reader = await account(admin, 'R_A'), peer = await account(admin, 'U_B');
  const library = await call(admin, 'post', '/libraries', { name: '真实问答转笔记合成库', description: 'Same-library multiple source validation' }); assert.equal(library.id, 1);
  const empty = await call(admin, 'post', '/libraries', { name: '转存隔离空库', description: 'Never used as a source' }); assert.equal(empty.id, 2);
  await call(admin, 'put', '/libraries/1/members', { userId: author.user.id, role: 'EDITOR' });
  for (const actor of [reader, peer]) for (const id of [1, 2]) await call(admin, 'put', '/libraries/' + id + '/members', { userId: actor.user.id, role: 'READER', canDownload: false });
  const first = await publish(admin, author, titles[0], '适用于公司员工的上海公务差旅。上海住宿报销上限为人民币500元/人/天。');
  const second = await publish(admin, author, titles[1], '适用于公司员工的上海公务差旅。申请差旅报销必须提交有效住宿发票及行程证明。');
  await configure(admin);
  let conversation = await call(reader, 'post', '/conversations/scoped', { title: '真实问答转笔记验收', libraryIds: [1] });
  languageGenerations++;
  const generated = await call(reader, 'post', '/conversations/' + conversation.id + '/turns', { version: conversation.version, requestId: randomUUID(), question });
  conversation = generated.conversation; const turn = generated.turns.at(-1);
  assert(turn && turn.engine !== 'mock-v1' && ['BUILTIN', 'PUBLISHED'].includes(turn.prompt.source));
  assert(/500/.test(turn.answer) && /发票/.test(turn.answer));
  assert.deepEqual([...new Set(turn.evidence.map(item => item.documentId))].sort((a, b) => a - b), [first.id, second.id].sort((a, b) => a - b));
  assert.equal(turn.evidence.length, 2, 'Single-library two-source answer must retain both references');
  for (const citation of turn.evidence) {
    assert(!citation.unavailable && citation.location);
    assert.equal(citation.version, [first, second].find(document => document.id === citation.documentId).version);
  }
  samples.push({ question, answer: turn.answer, engine: turn.engine, strategy: turn.strategy,
    conversationId: conversation.id, turnId: turn.id, citations: turn.evidence.map(item => ({ documentId: item.documentId, title: item.title, version: item.version, location: item.location })) });
  note('真实上传/解析与独立审核，沿用已批准语言模型一次生成500与凭证说明，并具有同库两份真实版本引用', { engine: turn.engine, citedDocumentCount: 2 });
  const frontend = path.join(root, 'frontend'), { preview } = await import(pathToFileURL(path.join(frontend, 'node_modules/vite/dist/node/index.js')));
  process.chdir(frontend); process.env.KNOWLEDGE_API_TARGET = api;
  server = await preview({ root: frontend, preview: { host: '127.0.0.1', port: 4197, strictPort: true } });
  browser = await chromium.launch({ channel: 'msedge', headless: true }); browserVersion = browser.version();
  context = await browser.newContext({ viewport: { width: 1440, height: 960 }, storageState: await reader.http.storageState() });
  page = await context.newPage(); page.setDefaultTimeout(22000); page.on('pageerror', error => errors.push(clean(error)));
  await page.route('**/*', route => ['localhost', '127.0.0.1'].includes(new URL(route.request().url()).hostname) ? route.continue() : route.abort());
  await page.goto(ui + '/workspace/chat/' + conversation.id); await button(page, '保存此回答为笔记').click();
  const panel = page.getByRole('dialog', { name: '保存回答为笔记', exact: true });
  await button(panel, '确认保存回答为笔记').waitFor(); await screenshot('save-confirmation');
  const endpoint = '/conversations/' + conversation.id + '/turns/' + turn.id + '/note';
  const created = page.waitForResponse(result => new URL(result.url()).pathname === '/api' + endpoint && result.request().method() === 'POST');
  await button(panel, '确认保存回答为笔记').click(); const createdResponse = await created; assert.equal(createdResponse.status(), 200);
  const saved = await createdResponse.json(); assert(saved.id && !saved.restricted && saved.origin === 'CONVERSATION');
  assert(saved.content.includes(question) && saved.content.includes(turn.answer) && saved.content.includes('## AI回答') && !saved.content.includes('## 模拟回答'));
  const repeated = await call(reader, 'post', endpoint, { version: conversation.version }); assert.equal(repeated.id, saved.id);
  assert.equal((await call(reader, 'get', '/notes')).filter(item => item.id === saved.id).length, 1);
  await button(panel, '打开已保存笔记').click(); await page.waitForURL('**/workspace/notes/' + saved.id);
  const editor = page.getByRole('region', { name: '笔记编辑器', exact: true });
  const body = editor.getByRole('textbox', { name: '正文（Markdown）', exact: true });
  await body.waitFor(); assert.equal(await body.inputValue(), saved.content);
  const sourceDetails = page.locator('.employee-note-sources'); assert.equal(await sourceDetails.getAttribute('open'), null);
  const origin = await call(reader, 'get', '/notes/' + saved.id + '/origin'); assert.equal(origin.engine, turn.engine); assert.equal(origin.evidence.length, 2);
  assert.deepEqual(origin.evidence.map(item => [item.documentId, item.version]).sort((a, b) => a[0] - b[0]), turn.evidence.map(item => [item.documentId, item.version]).sort((a, b) => a[0] - b[0]));
  const exportedResponse = await response(reader, 'get', '/notes/' + saved.id + '/export?version=' + saved.version);
  assert.equal(exportedResponse.status(), 200); assert.match(exportedResponse.headers()['content-disposition'] || '', /^attachment/i);
  const exported = await exportedResponse.text(); fs.writeFileSync(path.join(run, 'real-answer-note-export.md'), exported);
  const exportedPlain = exported.replace(/\\([\\`*_{}\[\]()#+.!<>|~-])/g, '$1');
  assert(exportedPlain.includes(turn.engine) && !exported.includes('模拟模型（未接真实模型）') && exported.includes(turn.answer));
  for (const document of [first, second]) assert(exported.includes(document.title) && exported.includes('版本：' + document.version));
  note('员工确认转存真实完整回答与双引用；重复提交返回原笔记，正文及导出使用真实AI标记，来源默认收起');
  for (const actor of [peer, admin]) for (const route of ['/notes/' + saved.id, '/notes/' + saved.id + '/origin', '/notes/' + saved.id + '/history', '/notes/' + saved.id + '/export?version=' + saved.version]) {
    const denied = await response(actor, 'get', route); assert.equal(denied.status(), 404); const text = await denied.text();
    assert(!text.includes(question) && !text.includes(turn.answer) && !text.includes(first.title));
  }
  assert.equal((await response(reader, 'post', '/notes/' + saved.id + '/submissions', { version: saved.version, libraryId: 1 })).status(), 403);
  note('另一读者及管理员都不能读取或导出私人笔记；仅有阅读权限的员工不能将笔记提交知识库');
  let writes = 0; page.on('request', req => { if (new URL(req.url()).pathname === '/api/notes/' + saved.id && req.method() === 'PUT') writes++; });
  const outage = route => route.request().method() === 'GET' ? route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"笔记读取临时故障"}' }) : route.continue();
  const pattern = '**/api/notes/' + saved.id; await page.route(pattern, outage);
  await body.dispatchEvent('compositionstart');
  const draft = saved.content + '\n\n## 我的办公整理\n\n这是尚未保存的整理草稿。'; await body.fill(draft);
  await page.getByText(/笔记读取临时故障/).waitFor({ timeout: 15000 }); assert(!(await editor.isVisible()));
  assert.equal(writes, 0); assert.equal((await call(reader, 'get', '/notes/' + saved.id)).content, saved.content); await screenshot('503-hidden-draft');
  await page.unroute(pattern, outage); await button(page, '重试').click(); await body.waitFor();
  assert.equal(await body.inputValue(), draft); assert.equal(writes, 0, 'Composition guard must keep this a deliberate unsaved-draft check');
  const put = page.waitForResponse(result => new URL(result.url()).pathname === '/api/notes/' + saved.id && result.request().method() === 'PUT');
  await body.dispatchEvent('compositionend'); await button(page, '立即保存').click(); assert.equal((await put).status(), 200);
  await until(async () => (await call(reader, 'get', '/notes/' + saved.id)).content === draft, 'explicit draft save');
  const edited = await call(reader, 'get', '/notes/' + saved.id); assert.equal(edited.version, saved.version + 1);
  assert.equal((await call(reader, 'post', endpoint, { version: conversation.version })).content, draft, 'Repeated conversion must not overwrite an edited note');
  note('真实笔记GET503隐藏编辑内容并保留内存草稿，成功复验后显式保存，重复转存不覆盖已编辑正文');
  await sourceDetails.locator('summary').click();
  await sourceDetails.getByText('AI 生成 · ' + turn.engine, { exact: false }).waitFor();
  assert.equal(await sourceDetails.locator('li').count(), 2);
  for (const document of [first, second]) await button(sourceDetails, '核对笔记原引用：' + document.title).waitFor();
  await screenshot('two-real-sources');
  await button(sourceDetails, '核对笔记原引用：' + first.title).click();
  const readerPanel = page.getByRole('dialog', { name: '原文阅读', exact: true }); await readerPanel.locator('.source-viewer').waitFor();
  await button(readerPanel, '返回来源').click(); await readerPanel.waitFor({ state: 'hidden' }); await body.waitFor(); assert.equal(await body.inputValue(), draft);
  await button(page, /切换到深色主题/).click(); await page.setViewportSize({ width: 390, height: 844 });
  await sourceDetails.scrollIntoViewIfNeeded(); assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1)); await screenshot('dark-mobile-sources');
  note('真实AI来源标记和双引用版本可展开核对，经原问答引用进入共享阅读器并返回原笔记，深色390px无横向溢出');
  await button(page, '版本历史').click(); await page.getByRole('region', { name: '版本历史', exact: true }).locator('.panel-row').first().waitFor();
  const history = await call(reader, 'get', '/notes/' + saved.id + '/history'); assert(history.length >= 2);
  const beforeRevocation = await call(admin, 'get', '/admin/round139/note/' + saved.id);
  assert.equal(beforeRevocation.id, edited.id); assert.equal(beforeRevocation.version, edited.version);
  assert.equal(beforeRevocation.contentSha256, digest(edited.content)); assert.equal(beforeRevocation.contentLength, edited.content.length);
  const currentSource = await call(admin, 'get', '/documents/' + second.id);
  await call(admin, 'put', '/documents/' + second.id + '/access', { version: currentSource.version, restricted: true, userIds: [admin.user.id] });
  await page.getByText('笔记来源受限，正文和历史当前不可访问。', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await body.count(), 0); assert.equal(await page.locator('.employee-note-sources').count(), 0);
  const restricted = await call(reader, 'get', '/notes/' + saved.id); assert(restricted.restricted && restricted.content === '' && restricted.title === '来源受限笔记');
  assert.equal(restricted.id, saved.id); assert.equal(restricted.version, edited.version);
  for (const route of ['/notes/' + saved.id + '/origin', '/notes/' + saved.id + '/history', '/notes/' + saved.id + '/history/0', '/notes/' + saved.id + '/export?version=' + edited.version]) {
    const denied = await response(reader, 'get', route); assert.equal(denied.status(), 404); const text = await denied.text();
    assert(!text.includes(turn.answer) && !text.includes(first.title) && !text.includes(second.title));
  }
  assert.equal((await response(reader, 'put', '/notes/' + saved.id, { title: '禁止绕过', content: '禁止覆盖源受限正文', version: edited.version })).status(), 404);
  const submitted = await response(reader, 'post', '/notes/' + saved.id + '/submissions', { version: edited.version, libraryId: 1 }); assert([403, 404].includes(submitted.status()));
  assert.equal((await response(reader, 'post', endpoint, { version: conversation.version })).status(), 409);
  const stillRestricted = await call(reader, 'get', '/notes/' + saved.id); assert.equal(stillRestricted.version, edited.version);
  const afterRevocation = await call(admin, 'get', '/admin/round139/note/' + saved.id);
  assert.deepEqual(afterRevocation, beforeRevocation, 'Source access revocation must preserve the raw saved note fields');
  await screenshot('revoked');
  note('真实来源ACL撤权后正文、引用、历史、导出及写入/送审/重新转存均不可旁路；笔记ID和版本保留，不删除记录', beforeRevocation);
  const from = new Date(Date.now() - 3600000).toISOString(), untilTime = new Date(Date.now() + 60000).toISOString();
  const ledger = await call(admin, 'get', '/admin/model-usage?' + new URLSearchParams({ from, until: untilTime, size: '50' }));
  const stages = ledger.items.map(item => ({ stage: item.stage, engine: item.engine, state: item.state, simulated: item.simulated, inputTokens: item.inputTokens, outputTokens: item.outputTokens }));
  assert(stages.some(item => item.stage === 'GENERATION' && item.state === 'SUCCEEDED' && !item.simulated));
  diagnostics = { realLanguageModel: turn.engine, conversationId: conversation.id, turnId: turn.id, noteId: saved.id,
    sourceDocuments: [first, second].map(document => ({ id: document.id, version: document.version })), beforeRevocation, afterRevocation, restrictedResult: restricted, stages };
  assert.equal(languageGenerations, 1); assert.deepEqual(errors, []);
}
main().catch(async error => {
  failure = clean(error); console.log('FAIL ' + failure);
  await page?.screenshot({ path: path.join(run, 'employee-answer-note-failure.png'), animations: 'disabled' }).catch(() => {});
}).finally(async () => {
  await context?.close(); await browser?.close(); await Promise.allSettled(contexts.map(actor => actor.dispose()));
  if (server) await new Promise(resolve => server.httpServer.close(resolve));
  fs.mkdirSync(path.join(root, 'docs/evidence'), { recursive: true });
  fs.writeFileSync(path.join(root, 'docs/evidence/employee-answer-note-e2e-summary.json'), JSON.stringify({
    round: 140, status: failure ? 'failed' : 'passed', recordedAt: new Date().toISOString(), checks, error: failure, browserErrors: errors,
    environment: { api, ui, database: 'isolated H2 MySQL mode', schema: 87, browser: 'Microsoft Edge', browserVersion, initialEmptyBaseline },
    syntheticOnly: true, realLanguageModel: true, languageModel: model, languageGenerations, connectionAttempts, samples, diagnostics, formalAcceptanceAdded: 0,
    limits: ['Development integration does not close full TC-048 workflow', 'Multiple citations here belong to the same source library; cross-library conversion remains unsupported',
      '503 unsaved-draft scenario uses the real IME composition guard to avoid accidental autosave', 'Raw-field preservation uses read-only SHA256 and length diagnostics guarded to the disposable round139 H2 and exact fixture administrator',
      '390px viewport is not a physical phone; no enterprise domain-wide quality or capacity claim'],
  }, null, 2) + '\n');
  if (failure) process.exitCode = 1;
});
