// node tools/note-editor-acceptance-e2e.cjs <private .local case directory> 046-01|046-02|046-03|049-01|049-02|049-03
// Start the named disposable H2 fixture afresh for each original case. Uses synthetic Markdown only.
const assert = require('node:assert/strict');
const { createHash, randomUUID } = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

const root = path.resolve(__dirname, '..');
const run = path.resolve(process.argv[2] || '');
const selected = process.argv[3];
assert(run.startsWith(path.join(root, '.local') + path.sep), 'Use a private isolated case directory');
assert(/^(046|049)-0[123]$/.test(selected), 'Choose an original TC-046 or TC-049 case');
const caseId = 'TC-' + selected;
const modules = process.env.PLAYWRIGHT_MODULE || path.join(
  fs.readFileSync(path.join(root, '.local/p5-current-acceptance-path.txt'), 'utf8').trim(),
  'node_modules/playwright',
);
const { chromium, request } = require(modules);
const api = 'http://127.0.0.1:18102';
const ui = 'http://127.0.0.1:4197';
const bootstrap = fs.readFileSync(path.join(run, 'bootstrap.txt'), 'utf8').trim();
const title = '隔离验收 · 笔记原版';
const original = '## 工作记录\n\n- 恢复范围\n- 审阅计划\n\n| 条目 | 状态 |\n| --- | --- |\n| 资料 | 已核对 |';
const secrets = [bootstrap];
const httpContexts = [];
const checks = [];
const browserErrors = [];
const screenshots = [];
const requestEvidence = [];
let browser, server, browserVersion, page, otherPage, failure, actual, diagnostics;
let initialEmptyBaseline = false;
let schema;

const digest = value => createHash('sha256').update(value).digest('hex');
const tidy = error => secrets.reduce((message, secret) => (
  secret ? message.split(secret).join('[redacted]') : message
), String(error?.stack || error)).slice(0, 3200);
const passes = description => {
  checks.push({ name: description, status: 'passed' });
  console.log('PASS ' + description);
};
const delay = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));
const button = (within, name) => within.getByRole('button', { name, exact: typeof name === 'string' });
const editor = at => at.getByRole('region', { name: '笔记编辑器', exact: true });
const body = at => editor(at).getByRole('textbox', { name: '正文（Markdown）', exact: true });
const nameField = at => editor(at).getByRole('textbox', { name: '笔记标题', exact: true });
const notePath = id => '/notes/' + id;
const defaultViewport = { width: 1440, height: 960 };

async function until(test, label, within = 15000) {
  const deadline = Date.now() + within;
  while (Date.now() < deadline) {
    if (await test()) return;
    await delay(80);
  }
  throw new Error('Timed out: ' + label);
}

async function fetch(actor, method, route, data, extraHeaders) {
  return actor.http[method]('/api' + route, {
    headers: { ...actor.csrf, ...extraHeaders },
    ...(data === undefined ? {} : { data }),
    timeout: 20000,
  });
}

async function call(actor, method, route, data, expected = 200, extraHeaders) {
  const result = await fetch(actor, method, route, data, extraHeaders);
  assert.equal(result.status(), expected, method + ' ' + route);
  const value = result.ok() ? await result.text() : '';
  return value ? JSON.parse(value) : null;
}

async function login(username, password) {
  const http = await request.newContext({ baseURL: api });
  httpContexts.push(http);
  async function csrf() {
    const token = await http.get('/api/auth/csrf');
    assert.equal(token.status(), 200);
    const info = await token.json();
    return { [info.headerName]: info.token };
  }
  const response = await http.post('/api/auth/login', {
    form: { username, password },
    headers: await csrf(),
  });
  assert.equal(response.status(), 200);
  const actor = { http, csrf: await csrf(), username, password };
  actor.user = await call(actor, 'get', '/auth/me');
  return actor;
}

async function createActor(admin, username) {
  const initial = 'Init!' + randomUUID(), password = 'Use!' + randomUUID();
  secrets.push(initial, password);
  await call(admin, 'post', '/admin/users', { username, password: initial, displayName: username });
  const account = await login(username, initial);
  await call(account, 'post', '/auth/password', { currentPassword: initial, newPassword: password });
  return login(username, password);
}

async function startBrowser() {
  const frontend = path.join(root, 'frontend');
  const { preview } = await import(pathToFileURL(path.join(frontend, 'node_modules/vite/dist/node/index.js')));
  process.chdir(frontend);
  process.env.KNOWLEDGE_API_TARGET = api;
  server = await preview({ root: frontend, preview: { host: '127.0.0.1', port: 4197, strictPort: true } });
  browser = await chromium.launch({ channel: 'msedge', headless: true });
  browserVersion = browser.version();
}

async function openAs(actor, route, viewport = defaultViewport) {
  const context = await browser.newContext({ viewport, storageState: await actor.http.storageState(), serviceWorkers: 'block' });
  const tab = await context.newPage();
  tab.setDefaultTimeout(16000);
  tab.on('pageerror', error => browserErrors.push(tidy(error)));
  await context.route('**/*', interception => (
    new URL(interception.request().url()).origin === ui ? interception.continue() : interception.abort()
  ));
  await tab.goto(ui + route);
  return tab;
}

async function screenshot(tab, label) {
  const filename = caseId + '-' + label + '.png';
  await tab.screenshot({ path: path.join(run, filename), animations: 'disabled' });
  screenshots.push(filename);
}

function waitResponse(tab, method, route) {
  const pending = tab.waitForResponse(response => (
    response.request().method() === method && new URL(response.url()).pathname === '/api' + route
  ));
  pending.catch(() => {});
  return pending;
}

function similarNote(response, expected) {
  for (const key of ['id', 'version', 'title', 'content']) assert.equal(response[key], expected[key], key);
  assert.equal(response.restricted, false);
  assert.equal(response.origin, 'MANUAL');
}

async function previewVersion(tab, version) {
  const toggle = button(tab, '版本历史');
  if (await toggle.getAttribute('aria-expanded') !== 'true') await toggle.click();
  const history = tab.getByRole('region', { name: '版本历史', exact: true });
  await history.getByRole('button').filter({ has: tab.getByText('V' + version, { exact: true }) }).click();
  await button(history, '恢复此版本').waitFor();
  return history;
}

async function visibleClean(tab, saved) {
  await until(async () => (
    await editor(tab).getByRole('status').filter({ hasText: /已保存/ }).count()
  ) === 1, 'save acknowledged in editor');
  assert.equal(await body(tab).inputValue(), saved.content);
  assert.equal(await nameField(tab).inputValue(), saved.title);
}

async function fixtureFingerprint(admin, saved) {
  const result = await call(admin, 'get', '/admin/round139/note/' + saved.id);
  assert.equal(result.version, saved.version);
  assert.equal(result.contentLength, saved.content.length);
  assert.equal(result.contentSha256, digest(saved.content));
  assert.equal(result.titleSha256, digest(saved.title));
  return result;
}

async function audit(admin, actor, noteId, actions) {
  const events = await call(admin, 'get', '/admin/audit');
  return events.filter(event => (
    event.actor === actor.username && event.resourceType === 'NOTE' &&
    actions.includes(event.action) && String(event.resourceId).split(':')[0] === String(noteId)
  )).map(({ id, action, resourceId, createdAt }) => ({ id, action, resourceId, createdAt }));
}

function rememberResponse(response, label) {
  const req = response.request();
  const evidence = {
    label, status: response.status(), method: req.method(), path: new URL(response.url()).pathname,
    requestId: response.headers()['x-request-id'] || req.headers()['x-request-id'] || null,
  };
  requestEvidence.push(evidence);
}

async function checkPrivacy(intruder, note) {
  assert.deepEqual(await call(intruder, 'get', '/notes'), []);
  await call(intruder, 'get', notePath(note.id), undefined, 404);
  await call(intruder, 'get', notePath(note.id) + '/history', undefined, 404);
}

async function automaticSave(admin, owner, outsider) {
  page = await openAs(owner, '/workspace/notes');
  const creating = waitResponse(page, 'POST', '/notes');
  await button(page, '新建笔记').click();
  const createdResponse = await creating;
  rememberResponse(createdResponse, 'create');
  assert.equal(createdResponse.status(), 200);
  const { id } = await createdResponse.json();
  await body(page).waitFor();
  const autosaving = waitResponse(page, 'PUT', notePath(id));
  const started = Date.now();
  await nameField(page).fill(title);
  await body(page).fill(original);
  const savedResponse = await autosaving;
  rememberResponse(savedResponse, 'autosave');
  assert.equal(savedResponse.status(), 200);
  const saved = await savedResponse.json();
  const elapsedMs = Date.now() - started;
  similarNote(saved, { id, version: 1, title, content: original });
  assert(elapsedMs <= 5500, 'Autosave reached the server within the suggested five-second window plus scheduling tolerance');
  await visibleClean(page, saved);
  await page.reload();
  await visibleClean(page, saved);
  await editor(page).getByText('仅自己可见', { exact: true }).waitFor();
  const stamp = editor(page).locator('time[datetime]');
  assert(Number.isFinite(Date.parse(saved.updatedAt)));
  assert.equal(Date.parse(await stamp.getAttribute('datetime')), Date.parse(saved.updatedAt));
  const preview = editor(page).locator('.note-preview');
  await preview.getByRole('heading', { name: '工作记录', exact: true }).waitFor();
  assert.equal(await preview.getByRole('listitem').count(), 2);
  await preview.getByRole('cell', { name: '已核对', exact: true }).waitFor();
  await checkPrivacy(outsider, saved);
  await checkPrivacy(admin, saved);
  await screenshot(page, 'autosave-reloaded');
  const events = await audit(admin, owner, id, ['NOTE_CREATED', 'NOTE_UPDATED']);
  assert.equal(events.filter(entry => entry.action === 'NOTE_CREATED').length, 1);
  assert.equal(events.filter(entry => entry.action === 'NOTE_UPDATED').length, 1);
  passes('浏览器新建并自动保存完整 Markdown，刷新后标题、列表和表格恢复，保存时间取自服务器，其他员工及管理员普通接口均无法读取');
  return { saved, elapsedMs, events };
}

async function makeNote(actor) {
  const { id } = await call(actor, 'post', '/notes', { title, content: original, version: 0 });
  const saved = await call(actor, 'get', notePath(id));
  similarNote(saved, { id, version: 0, title, content: original });
  return saved;
}

async function recoverDraft(tab, local) {
  await tab.getByText(/发现未同步草稿/).waitFor();
  await button(tab, '恢复草稿').click();
  assert.equal(await body(tab).inputValue(), local);
}

async function offlineDraft(admin, owner, saved) {
  const local = original + '\n\n断网编辑保留的附注';
  page = await openAs(owner, '/workspace' + notePath(saved.id), { width: 390, height: 844 });
  await visibleClean(page, saved);
  await page.context().setOffline(true);
  await body(page).fill(local);
  await editor(page).getByRole('status').filter({ hasText: /尚未同步/ }).waitFor();
  await page.getByText(/同一标签页/).waitFor();
  assert.equal(await editor(page).getByRole('status').filter({ hasText: /^已保存/ }).count(), 0);
  const browserStorage = await page.evaluate(marker => ({
    inTab: Object.values(sessionStorage).some(value => value.includes(marker)),
    inLocal: Object.values(localStorage).some(value => value.includes(marker)),
  }), '断网编辑保留的附注');
  assert.deepEqual(browserStorage, { inTab: true, inLocal: false });
  similarNote(await call(owner, 'get', notePath(saved.id)), saved);
  await screenshot(page, 'offline-unsynced');
  await page.context().setOffline(false);
  // Continue in the same tab because the recovery checkpoint is stored in sessionStorage.
  page.once('dialog', dialog => dialog.accept());
  await page.reload();
  await recoverDraft(page, local);
  await until(async () => (await call(owner, 'get', notePath(saved.id))).content === local, 'recovered draft autosaved');
  const synced = await call(owner, 'get', notePath(saved.id));
  assert.equal(synced.version, saved.version + 1);
  await visibleClean(page, synced);
  assert.equal(await page.evaluate(marker => Object.values(sessionStorage).some(
    value => value.includes(marker),
  ), '断网编辑保留的附注'), false);
  const history = await call(owner, 'get', notePath(saved.id) + '/history');
  assert.deepEqual(history.map(item => item.version), [synced.version, saved.version]);
  await screenshot(page, 'recovered-after-refresh');
  const events = await audit(admin, owner, saved.id, ['NOTE_UPDATED']);
  assert.equal(events.length, 1);
  passes('真实断网写入时明确显示尚未同步，服务器确认保存版保持完整，同一标签页刷新后可恢复草稿并完成保存');
  return { saved: synced, events };
}

async function fastNavigation(admin, owner, saved) {
  const confirmed = { ...saved, content: original + '\n\n先保存的确认内容', version: saved.version + 1 };
  const local = confirmed.content + '\n\n快速输入后切换页面的内容。';
  page = await openAs(owner, '/workspace' + notePath(saved.id));
  await visibleClean(page, saved);
  const writing = waitResponse(page, 'PUT', notePath(saved.id));
  await body(page).fill(confirmed.content);
  await button(editor(page), '立即保存').click();
  const written = await writing;
  rememberResponse(written, 'confirmed-save-before-navigation');
  assert.equal(written.status(), 200);
  similarNote(await written.json(), confirmed);
  await visibleClean(page, confirmed);
  let unsentWrites = 0;
  const shouldMatch = url => url.pathname === '/api' + notePath(saved.id);
  const blockWrite = route => {
    if (route.request().method() !== 'PUT') return route.fallback();
    unsentWrites++;
    return route.abort();
  };
  await page.route(shouldMatch, blockWrite);
  await body(page).fill(local);
  page.once('dialog', dialog => dialog.accept());
  await button(page, '全部笔记').click();
  await page.waitForURL(ui + '/workspace/notes');
  similarNote(await call(owner, 'get', notePath(saved.id)), confirmed);
  await page.unroute(shouldMatch, blockWrite);
  const item = button(page, new RegExp('^' + title.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')));
  await item.click();
  await page.getByText(/发现未同步草稿/).waitFor();
  assert.equal(await body(page).inputValue(), confirmed.content);
  similarNote(await call(owner, 'get', notePath(saved.id)), confirmed);
  await screenshot(page, 'recovery-prompt-after-navigation');
  await recoverDraft(page, local);
  await until(async () => (await call(owner, 'get', notePath(saved.id))).content === local, 'recovered final text saved');
  const synced = await call(owner, 'get', notePath(saved.id));
  assert.equal(synced.version, confirmed.version + 1);
  const retainedRevision = await call(owner, 'get', notePath(saved.id) + '/history/' + confirmed.version);
  similarNote(retainedRevision, confirmed);
  assert.equal((await audit(admin, owner, saved.id, ['NOTE_UPDATED'])).length, 2);
  passes('快速输入后切换再返回，已确认版本保持原正文，未提交的编辑另有恢复提示，用户确认后才同步');
  return { saved: synced, confirmedVersion: confirmed.version, suppressedWriteAttempts: unsentWrites };
}

async function restoreHistory(admin, owner, second, saved) {
  const route = notePath(saved.id), editedBody = original + '\n\nA 会话已保存的新内容';
  page = await openAs(owner, '/workspace' + route);
  otherPage = await openAs(second, '/workspace' + route);
  await visibleClean(page, saved);
  await visibleClean(otherPage, saved);
  const writing = waitResponse(page, 'PUT', route);
  await body(page).fill(editedBody);
  await button(editor(page), '立即保存').click();
  const response = await writing;
  rememberResponse(response, 'save-before-restore');
  assert.equal(response.status(), 200);
  const updated = await response.json();
  similarNote(updated, { ...saved, version: saved.version + 1, content: editedBody });
  await visibleClean(page, updated);
  const history = await previewVersion(page, saved.version);
  await history.getByRole('heading', { name: '工作记录', exact: true }).waitFor();
  const returning = waitResponse(page, 'POST', route + '/restore');
  page.once('dialog', dialog => dialog.accept());
  await button(history, '恢复此版本').click();
  const receipt = await returning;
  rememberResponse(receipt, 'restore-history-version');
  assert.equal(receipt.status(), 200);
  const restored = await receipt.json();
  similarNote(restored, { ...saved, version: updated.version + 1 });
  await visibleClean(page, restored);
  await otherPage.reload();
  await visibleClean(otherPage, restored);
  const versions = (await call(owner, 'get', route + '/history')).map(item => item.version);
  assert.deepEqual(versions, [restored.version, updated.version, saved.version]);
  similarNote(await call(owner, 'get', route + '/history/' + updated.version), updated);
  const events = await audit(admin, owner, saved.id, ['NOTE_VERSION_RESTORED']);
  assert.equal(events.length, 1);
  await screenshot(page, 'history-restored-new-version');
  passes('A 会话查看并恢复旧版本后产生新版本，历史保留新旧正文，B 会话刷新看到同一结果');
  return { saved: restored, versions, events };
}

async function concurrentEdits(admin, owner, second, saved) {
  const route = notePath(saved.id);
  const a = original + '\n\nA 浏览器先确认保存的内容';
  const b = original + '\n\nB 浏览器基于旧版本的本地草稿';
  page = await openAs(owner, '/workspace' + route);
  otherPage = await openAs(second, '/workspace' + route);
  await visibleClean(page, saved);
  await visibleClean(otherPage, saved);
  const matchesNote = url => url.pathname === '/api' + route;
  // Keep the second tab's detail poll from seeing A's change until B submits its genuine stale edit.
  let blockedRead = true;
  await otherPage.route(matchesNote, async interception => {
    if (interception.request().method() === 'GET' && blockedRead) {
      await until(() => !blockedRead, 'allow detail reads after the first stale save', 16000);
    }
    return interception.fallback();
  });
  let firstBWrite = true;
  await otherPage.route(matchesNote, async interception => {
    if (interception.request().method() !== 'PUT' || !firstBWrite) return interception.fallback();
    firstBWrite = false;
    const outgoing = await interception.fetch();
    blockedRead = false;
    await interception.fulfill({ response: outgoing });
  });
  const writing = waitResponse(page, 'PUT', route);
  await body(page).fill(a);
  await button(editor(page), '立即保存').click();
  const written = await writing;
  rememberResponse(written, 'tab-a-save');
  assert.equal(written.status(), 200);
  const acceptedA = await written.json();
  similarNote(acceptedA, { ...saved, version: saved.version + 1, content: a });
  await visibleClean(page, acceptedA);
  const trying = waitResponse(otherPage, 'PUT', route);
  await body(otherPage).fill(b);
  await button(editor(otherPage), '立即保存').click();
  const stale = await trying;
  rememberResponse(stale, 'tab-b-stale-save');
  assert.equal(stale.request().postDataJSON().version, saved.version);
  assert.equal(stale.status(), 409);
  const compare = otherPage.getByRole('region', { name: '版本冲突', exact: true });
  await compare.getByText(/A 浏览器先确认保存的内容/).waitFor();
  await button(compare, '采用服务器版本').waitFor();
  assert.equal(await body(otherPage).inputValue(), b);
  similarNote(await call(owner, 'get', route), acceptedA);
  await screenshot(otherPage, 'conflict-keeps-both-versions');
  const reviewedSave = waitResponse(otherPage, 'PUT', route);
  await button(compare, '保留草稿并提交').click();
  const accepted = await reviewedSave;
  rememberResponse(accepted, 'tab-b-explicit-resolution');
  assert.equal(accepted.request().postDataJSON().version, acceptedA.version);
  assert.equal(accepted.status(), 200);
  const reconciled = await accepted.json();
  similarNote(reconciled, { ...saved, version: acceptedA.version + 1, content: b });
  await compare.waitFor({ state: 'hidden' });
  await visibleClean(otherPage, reconciled);
  const prior = await call(owner, 'get', route + '/history/' + acceptedA.version);
  similarNote(prior, acceptedA);
  const events = await audit(admin, owner, saved.id, ['NOTE_UPDATED']);
  assert.equal(events.length, 2);
  passes('两个独立登录的浏览器遇到真实旧版本409，服务器正文和本地草稿并存，用户显式提交后保留双方历史');
  return { saved: reconciled, previousVersion: acceptedA.version, events };
}

async function restoreReplay(admin, owner, second, outsider, saved) {
  const route = notePath(saved.id), restorePath = route + '/restore';
  const updated = await call(owner, 'put', route, {
    version: saved.version, title: saved.title, content: original + '\n\n恢复前的修改',
  });
  page = await openAs(owner, '/workspace' + route);
  otherPage = await openAs(second, '/workspace' + route);
  await visibleClean(page, updated);
  await visibleClean(otherPage, updated);
  const history = await previewVersion(page, saved.version);
  let lostReceipt;
  await page.route(url => url.pathname === '/api' + restorePath, async interception => {
    // Forward the first request to the real backend, then lose its response before it reaches the page.
    const response = await interception.fetch();
    const request = interception.request();
    lostReceipt = {
      status: response.status(), body: await response.json(),
      key: request.headers()['idempotency-key'], payload: request.postDataJSON(),
    };
    await interception.abort('connectionreset');
  }, { times: 1 });
  page.once('dialog', dialog => dialog.accept());
  await button(history, '恢复此版本').click();
  await button(editor(page), '重试恢复').waitFor();
  assert.equal(lostReceipt?.status, 200);
  similarNote(await call(owner, 'get', route), { ...saved, version: updated.version + 1 });
  await screenshot(page, 'committed-restore-with-lost-response');
  const returning = waitResponse(page, 'POST', restorePath);
  await button(editor(page), '重试恢复').click();
  const receipt = await returning;
  rememberResponse(receipt, 'restore-retry-in-browser');
  assert.equal(receipt.status(), 200);
  const restored = await receipt.json();
  similarNote(restored, { ...saved, version: updated.version + 1 });
  const key = receipt.request().headers()['idempotency-key'];
  assert.match(key || '', /^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/i);
  const payload = receipt.request().postDataJSON(), headers = { 'Idempotency-Key': key };
  assert.deepEqual(payload, { currentVersion: updated.version, targetVersion: saved.version });
  assert.equal(key, lostReceipt.key);
  assert.deepEqual(payload, lostReceipt.payload);
  assert.deepEqual(restored, lostReceipt.body);
  const [repeatOne, repeatTwo] = await Promise.all([
    call(owner, 'post', restorePath, payload, 200, headers),
    call(second, 'post', restorePath, payload, 200, headers),
  ]);
  assert.deepEqual(repeatOne, restored);
  assert.deepEqual(repeatTwo, restored);
  await call(owner, 'post', restorePath, { ...payload, targetVersion: updated.version }, 409, headers);
  await call(outsider, 'post', restorePath, payload, 404, headers);
  await call(owner, 'post', restorePath, payload, 409);
  await page.reload();
  await visibleClean(page, restored);
  await otherPage.reload();
  await visibleClean(otherPage, restored);
  const versions = (await call(owner, 'get', route + '/history')).map(item => item.version);
  assert.deepEqual(versions, [restored.version, updated.version, saved.version]);
  await screenshot(page, 'single-restore-after-replay-and-refresh');
  const later = await call(owner, 'put', route, {
    version: restored.version, title: restored.title, content: restored.content + '\n\n恢复后的新编辑',
  });
  assert.deepEqual(await call(second, 'post', restorePath, payload, 200, headers), restored);
  similarNote(await call(owner, 'get', route), later);
  const after = (await call(owner, 'get', route + '/history')).map(item => item.version);
  assert.deepEqual(after, [later.version, ...versions]);
  const events = await audit(admin, owner, saved.id, ['NOTE_VERSION_RESTORED']);
  assert.equal(events.length, 1);
  passes('恢复已提交但回执丢失，浏览器重试复用同一恢复键；两个会话并发回放后仅留一次快照和审计，刷新一致且较晚编辑不被覆盖');
  return { saved: later, restoreVersion: restored.version, versions: after, restoreRequestKey: key, events };
}

const descriptions = {
  '046-01': '通过员工页面创建并自动保存标题、列表、表格，刷新后正文完整。界面显示服务端保存时间及仅自己可见，其他账户和管理员普通接口均隐藏。',
  '046-02': '断网编辑显示草稿尚未同步与同一标签页恢复路径，期间服务器原版保持。恢复网络并刷新，选择恢复草稿后仅保存一次。',
  '046-03': '确认保存后快速输入并切换页面，返回时显示未同步草稿恢复提示，已保存版本及其历史保持完整。用户恢复后才提交新内容。',
  '049-01': '同一笔记两个独立会话中，A 查看并恢复旧正文，恢复产生新版本与单条审计，B 刷新读取同一正文和版本。',
  '049-02': 'B 以旧版本实际提交收到409，界面保留本地草稿和服务器内容及两种选择。显式解决后新版本保存，先前内容可从历史追溯。',
  '049-03': '首次恢复提交后响应丢失，浏览器重试沿用原请求键。两个会话并发重放并刷新，历史只新增一次恢复版本和一次审计。冲突参数拒绝，后续编辑保留。',
};

async function main() {
  const admin = await login('round139_admin', bootstrap);
  const initial = await call(admin, 'get', '/admin/round139/baseline');
  schema = initial.schema;
  assert.equal(schema, 88);
  for (const key of ['libraries', 'documents', 'conversations', 'turns']) {
    assert.equal(initial[key], 0, 'Fresh isolated baseline: ' + key);
  }
  assert.deepEqual(await call(admin, 'get', '/notes'), []);
  const owner = await createActor(admin, 'U_A');
  const outsider = await createActor(admin, 'U_B');
  assert.deepEqual(await call(owner, 'get', '/notes'), []);
  assert.deepEqual(await call(outsider, 'get', '/notes'), []);
  initialEmptyBaseline = true;
  await startBrowser();
  let result;
  if (selected === '046-01') {
    result = await automaticSave(admin, owner, outsider);
  } else {
    const saved = await makeNote(owner);
    if (selected === '046-02') result = await offlineDraft(admin, owner, saved);
    if (selected === '046-03') result = await fastNavigation(admin, owner, saved);
    if (selected.startsWith('049')) {
      const second = await login(owner.username, owner.password);
      assert.equal(second.user.id, owner.user.id);
      if (selected === '049-01') result = await restoreHistory(admin, owner, second, saved);
      if (selected === '049-02') result = await concurrentEdits(admin, owner, second, saved);
      if (selected === '049-03') result = await restoreReplay(admin, owner, second, outsider, saved);
    }
  }
  const { saved, ...details } = result;
  diagnostics = { ...details, fingerprint: await fixtureFingerprint(admin, saved) };
  assert.deepEqual(browserErrors, []);
  actual = descriptions[selected];
  passes(caseId + ' 核对浏览器、HTTP、数据库指纹和审计通过');
}

main().catch(async error => {
  failure = tidy(error);
  console.log('FAIL ' + failure);
  if (page) await screenshot(page, 'failure-a').catch(() => {});
  if (otherPage) await screenshot(otherPage, 'failure-b').catch(() => {});
}).finally(async () => {
  await browser?.close();
  await Promise.allSettled(httpContexts.map(context => context.dispose()));
  if (server) await new Promise(resolve => server.httpServer.close(resolve));
  fs.mkdirSync(path.join(root, 'docs/evidence'), { recursive: true });
  const status = failure ? 'failed' : 'passed';
  fs.writeFileSync(path.join(root, 'docs/evidence/note-editor-acceptance-' + selected + '-summary.json'), JSON.stringify({
    round: 142, status, case: { id: caseId, status, actual }, recordedAt: new Date().toISOString(),
    checks, error: failure, browserErrors, requests: requestEvidence, diagnostics, screenshots,
    environment: { api, ui, database: 'isolated H2 MySQL mode', schema, browser: 'Microsoft Edge', browserVersion, initialEmptyBaseline },
    syntheticOnly: true, realLanguageModel: false, languageGenerations: 0,
  }, null, 2) + '\n');
  if (failure) process.exitCode = 1;
});
