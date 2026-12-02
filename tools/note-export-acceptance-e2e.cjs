// node tools/note-export-acceptance-e2e.cjs <private .local case directory> 050-01|050-02|050-03
// Each execution requires a fresh, named H2 fixture. Only synthetic content and the mock model are used.
const assert = require('node:assert/strict');
const { createHash, randomUUID } = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

const root = path.resolve(__dirname, '..');
const run = path.resolve(process.argv[2] || '');
const selected = process.argv[3];
const attachmentAcceptance = process.argv[4] === '--with-attachments'
  ? require('./note-attachment-acceptance-e2e.cjs') : null;
assert(run.startsWith(path.join(root, '.local') + path.sep), 'Use a private isolated case directory');
assert(/^050-0[123]$/.test(selected), 'Choose an original TC-050 case');
assert(!attachmentAcceptance || selected !== '050-02', 'Attachment acceptance extends TC-050-01 and TC-050-03');
const caseId = 'TC-' + selected;
const modules = process.env.PLAYWRIGHT_MODULE || path.join(
  fs.readFileSync(path.join(root, '.local/p5-current-acceptance-path.txt'), 'utf8').trim(),
  'node_modules/playwright',
);
const { chromium, request } = require(modules);
const api = 'http://127.0.0.1:18102';
const ui = 'http://127.0.0.1:4197';
const bootstrap = fs.readFileSync(path.join(run, 'bootstrap.txt'), 'utf8').trim();
const contexts = [], checks = [], browserErrors = [], screenshots = [], requests = [];
const secrets = [bootstrap];
const diagnostics = {};
let browser, server, page, failure, browserVersion, schema, actual;
let initialEmptyBaseline = false;
let mockGenerations = 0;

const keyword = '整理核验稀有词';
const title = '项目整理验收笔记';
const folder = '验收资料夹';
const tag = '验收导出标签';
const table = '## 核对结果\n\n| 条目 | 状态 |\n| --- | --- |\n| ' + keyword + ' | 已核对 |';
const sourceTitle = '导出来源核验资料';
const sourceMarker = '合成原文边界标记八七三';
const question = sourceTitle;
const unmet = attachmentAcceptance ? [] : selected === '050-01'
  ? ['受控笔记附件说明尚无产品入口，未按原附件条件执行']
  : selected === '050-03'
    ? ['笔记附件及独立附件权限尚无产品入口，未执行受限附件实物打包条件']
    : [];

const digest = value => createHash('sha256').update(value).digest('hex');
const tidy = error => secrets.reduce((value, secret) =>
  secret ? value.split(secret).join('[redacted]') : value, String(error?.stack || error)).slice(0, 3600);
const button = (within, name) => within.getByRole('button', { name, exact: typeof name === 'string' });
const textbox = (within, name) => within.getByRole('textbox', { name, exact: true });
const combo = (within, name) => within.getByRole('combobox', { name, exact: true });
const dialog = (within, name) => within.getByRole('dialog', { name, exact: true });
const notePath = id => '/notes/' + id;
const exportPath = note => notePath(note.id) + '/export?version=' + note.version;
const savePass = name => {
  checks.push({ name, status: 'passed' });
  console.log('PASS ' + name);
};

async function hit(actor, method, route, data) {
  return actor.http[method]('/api' + route, {
    headers: actor.csrf, ...(data === undefined ? {} : { data }), timeout: 20000,
  });
}

async function call(actor, method, route, data, expected = 200) {
  const response = await hit(actor, method, route, data);
  assert.equal(response.status(), expected, method + ' ' + route);
  const value = response.ok() ? await response.text() : '';
  return value ? JSON.parse(value) : null;
}

async function login(username, password) {
  const http = await request.newContext({ baseURL: api });
  contexts.push(http);
  async function csrf() {
    const response = await http.get('/api/auth/csrf');
    assert.equal(response.status(), 200);
    const value = await response.json();
    return { [value.headerName]: value.token };
  }
  assert.equal((await http.post('/api/auth/login', { form: { username, password }, headers: await csrf() })).status(), 200);
  const actor = { http, csrf: await csrf(), username };
  actor.user = await call(actor, 'get', '/auth/me');
  return actor;
}

async function account(admin, username) {
  const initial = 'Init!' + randomUUID(), password = 'Use!' + randomUUID();
  secrets.push(initial, password);
  await call(admin, 'post', '/admin/users', { username, password: initial, displayName: username });
  const actor = await login(username, initial);
  await call(actor, 'post', '/auth/password', { currentPassword: initial, newPassword: password });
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

async function openAs(actor, route, viewport = { width: 1440, height: 960 }) {
  const context = await browser.newContext({
    storageState: await actor.http.storageState(), viewport, serviceWorkers: 'block', acceptDownloads: true,
  });
  const tab = await context.newPage();
  tab.setDefaultTimeout(17000);
  tab.on('pageerror', error => browserErrors.push(tidy(error)));
  await context.route('**/*', route =>
    new URL(route.request().url()).origin === ui ? route.continue() : route.abort());
  await tab.goto(ui + route);
  return tab;
}

async function screenshot(tab, name) {
  const filename = caseId + '-' + name + '.png';
  assert(await tab.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1),
    'View must fit the browser viewport: ' + name);
  await tab.screenshot({ path: path.join(run, filename), animations: 'disabled' });
  screenshots.push(filename);
}

function responseFor(tab, method, route) {
  const pending = tab.waitForResponse(response =>
    response.request().method() === method && new URL(response.url()).pathname === '/api' + route);
  pending.catch(() => {});
  return pending;
}

function track(response, label) {
  requests.push({
    label, status: response.status(), path: new URL(response.url()).pathname,
    requestId: response.headers()['x-request-id'] || null,
  });
}

async function noteFor(actor, name, content) {
  const { id } = await call(actor, 'post', '/notes', { title: name, content, version: 0 });
  return call(actor, 'get', notePath(id));
}

async function updateNote(actor, note, name, content) {
  return call(actor, 'put', notePath(note.id), { title: name, content, version: note.version });
}

async function sourcedNote(admin, owner) {
  const library = await call(admin, 'post', '/libraries', { name: '导出隔离合成库', description: '' });
  await call(admin, 'put', '/libraries/' + library.id + '/members', {
    userId: owner.user.id, role: 'EDITOR', canDownload: true,
  });
  const response = await owner.http.post('/api/libraries/' + library.id + '/documents', {
    headers: owner.csrf, multipart: {
      file: { name: sourceTitle + '.txt', mimeType: 'text/plain', buffer: Buffer.from(sourceTitle + '\n\n' + sourceMarker) },
    },
  });
  assert.equal(response.status(), 200);
  const { id } = await response.json();
  const documentRoute = '/documents/' + id;
  const draft = await call(owner, 'get', documentRoute);
  assert.equal(draft.parseState, 'READY', 'Plain text fixture must not require the document processor');
  await call(owner, 'post', documentRoute + '/transition', { version: draft.version, action: 'submit' });
  const submitted = await call(admin, 'get', documentRoute);
  await call(admin, 'post', documentRoute + '/transition', { version: submitted.version, action: 'approve' });
  let source = await call(admin, 'get', documentRoute);
  if (attachmentAcceptance) {
    await call(admin, 'put', documentRoute + '/access', {
      version: source.version, restricted: true, userIds: [owner.user.id, admin.user.id],
    });
    source = await call(admin, 'get', documentRoute);
  }
  const conversation = await call(owner, 'post', '/conversations', { libraryId: library.id, title: '合成引用问答' });
  const answered = await call(owner, 'post', '/conversations/' + conversation.id + '/turns', {
    question, version: conversation.version, requestId: randomUUID(),
  });
  assert.equal(answered.turns.length, 1);
  const turn = answered.turns[0];
  assert.equal(turn.engine, 'mock-v1', 'Fixture must use the mock model');
  assert(turn.evidence.some(item => item.documentId === id && item.version === source.version));
  mockGenerations++;
  const note = await call(owner, 'post', '/conversations/' + conversation.id + '/turns/' + turn.id + '/note', {
    version: answered.conversation.version,
  });
  assert.equal(note.origin, 'CONVERSATION');
  return { note, source };
}

async function audit(admin, actor, action, resourceType, id) {
  const all = await call(admin, 'get', '/admin/audit');
  return all.filter(row => row.actor === actor.username && row.action === action
    && row.resourceType === resourceType && String(row.resourceId).split(':')[0] === String(id))
    .map(({ id, resourceId, createdAt }) => ({ id, resourceId, createdAt }));
}

async function fingerprint(admin, note) {
  const stored = await call(admin, 'get', '/admin/round139/note/' + note.id);
  assert.equal(stored.version, note.version);
  assert.equal(stored.titleSha256, digest(note.title));
  assert.equal(stored.contentSha256, digest(note.content));
  return stored;
}

async function downloadNote(tab, note) {
  const response = responseFor(tab, 'GET', notePath(note.id) + '/export');
  const pending = tab.waitForEvent('download');
  pending.catch(() => {});
  await button(tab, '导出 Markdown').click();
  const receipt = await response;
  track(receipt, 'browser-export');
  assert.equal(receipt.status(), 200);
  assert.equal(new URL(receipt.url()).searchParams.get('version'), String(note.version));
  assert.match(receipt.headers()['cache-control'] || '', /no-store/i);
  assert.match(receipt.headers()['content-disposition'] || '', /^attachment\b/i);
  const file = await pending;
  const filename = file.suggestedFilename();
  assert.match(filename, new RegExp('^笔记-' + note.id + '-.*\\.md$'));
  assert(!/[<>:"/\\|?*\x00-\x1f]/.test(filename), 'Windows filename characters must be legal');
  const bytes = fs.readFileSync(await file.path());
  const markdown = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
  assert.equal(Number(receipt.headers()['content-length']), bytes.length);
  assert(markdown.includes(note.content), 'Complete original Markdown body must be preserved');
  return { filename, markdown, sha256: digest(bytes), byteLength: bytes.length };
}

async function verifyNoExport(actor, note) {
  const response = await hit(actor, 'get', exportPath(note));
  const missing = await hit(actor, 'get', exportPath({ ...note, id: note.id + 1000000 }));
  track(response, 'denied-export');
  assert.equal(response.status(), 404);
  assert.equal(missing.status(), 404);
  assert(!response.headers()['content-disposition'] && !missing.headers()['content-disposition']);
  const deniedBody = await response.text();
  assert.equal(deniedBody, await missing.text(), 'Denial must match a nonexistent note');
  for (const value of [note.title, note.content, sourceTitle, sourceMarker])
    assert(!deniedBody.includes(value), 'Denial must not disclose note or source text');
}

async function createGroup(tab, manager, kind, name) {
  await combo(manager, '分类类型').selectOption(kind);
  await textbox(manager, '分类名称').fill(name);
  const created = responseFor(tab, 'POST', '/note-groups');
  await button(manager, '创建分类').click();
  const receipt = await created;
  assert.equal(receipt.status(), 200);
  const group = await receipt.json();
  assert.equal(group.name, name);
  assert.equal(group.kind, kind);
  await button(manager, '重命名分类：' + name).waitFor();
  return group;
}

async function organize(admin, owner) {
  const { note: initial, source } = await sourcedNote(admin, owner);
  const note = await updateNote(owner, initial, title, initial.content + '\n\n' + table);
  const other = await noteFor(owner, '未归类的对照笔记', table);
  page = await openAs(owner, '/workspace/notes');
  await button(page, '管理分类').click();
  const manager = dialog(page, '管理笔记分类');
  const folderGroup = await createGroup(page, manager, 'FOLDER', folder);
  const initialTag = await createGroup(page, manager, 'TAG', '临时导出标签');
  await button(manager, '重命名分类：' + initialTag.name).click();
  await textbox(manager, '分类名称').fill(tag);
  const renamed = responseFor(page, 'PUT', '/note-groups/' + initialTag.id);
  await button(manager, '保存分类名称').click();
  const rename = await renamed;
  assert.equal(rename.status(), 200);
  const tagGroup = await rename.json();
  assert.equal(tagGroup.name, tag);
  assert.equal(tagGroup.version, initialTag.version + 1);
  const renamedTag = button(manager, '重命名分类：' + tag);
  await renamedTag.click({ trial: true });
  await button(manager, '关闭').click();
  await manager.waitFor({ state: 'hidden' });

  await button(page, new RegExp('^' + title)).click();
  await button(page, '整理分类').click();
  const filing = dialog(page, '整理笔记分类');
  await combo(filing, '笔记所属文件夹').selectOption(String(folderGroup.id));
  await filing.getByRole('checkbox', { name: tag, exact: true }).check();
  const saved = responseFor(page, 'PUT', notePath(note.id) + '/organization');
  await button(filing, '保存归类').click();
  assert.equal((await saved).status(), 200);
  const organization = await call(owner, 'get', notePath(note.id) + '/organization');
  assert.equal(organization.folderId, folderGroup.id);
  assert.deepEqual(organization.tagIds, [tagGroup.id]);
  assert.equal((await call(owner, 'get', notePath(note.id))).version, note.version);
  await filing.waitFor({ state: 'hidden' });
  await button(page, '全部笔记').click();
  const searchBox = page.getByRole('searchbox', { name: '检索我的笔记', exact: true });
  await searchBox.fill(keyword);
  await button(page, new RegExp('^' + other.title)).waitFor();
  const matching = '/notes/search?' + new URLSearchParams({
    q: keyword, folderId: String(folderGroup.id), tagId: String(tagGroup.id),
  });
  await combo(page, '按文件夹筛选笔记').selectOption(String(folderGroup.id));
  const browserSearch = page.waitForResponse(response => {
    const url = new URL(response.url());
    return response.request().method() === 'GET' && url.pathname === '/api/notes/search' &&
      url.searchParams.get('q') === keyword && url.searchParams.get('folderId') === String(folderGroup.id) &&
      url.searchParams.get('tagId') === String(tagGroup.id);
  });
  browserSearch.catch(() => {});
  await combo(page, '按标签筛选笔记').selectOption(String(tagGroup.id));
  const searched = await browserSearch;
  assert.equal(searched.status(), 200);
  assert.deepEqual((await searched.json()).map(item => item.id), [note.id]);
  await button(page, new RegExp('^' + other.title)).waitFor({ state: 'hidden' });
  await button(page, new RegExp('^' + title)).waitFor();
  assert.deepEqual((await call(owner, 'get', matching)).map(item => item.id), [note.id]);
  await screenshot(page, 'classification-filter-results');
  await button(page, new RegExp('^' + title)).click();
  const attachment = attachmentAcceptance
    ? await attachmentAcceptance.attachAndDownload({ page, note, admin, owner, call, audit, screenshot, responseFor, track })
    : null;
  const downloaded = await downloadNote(page, note);
  assert(downloaded.markdown.startsWith('# ' + title + '\n\n'));
  assert(downloaded.markdown.includes('AI来源标记：模拟模型'));
  assert(downloaded.markdown.includes('来源：' + sourceTitle + '；资料ID：' + source.id + '；版本：' + source.version));
  assert(downloaded.filename.includes(title));
  if (attachment) {
    attachmentAcceptance.assertMarkdownAttachment(downloaded.markdown, attachment);
    diagnostics.attachment = { id: attachment.id, filename: attachment.name, sha256: digest(attachment.bytes) };
    savePass('从知识库选择受控附件，独立保存与下载原件，Markdown保留文件名、标题及版本说明');
  }
  await screenshot(page, 'editor-and-export');
  diagnostics.fingerprint = await fingerprint(admin, note);
  diagnostics.export = { filename: downloaded.filename, sha256: downloaded.sha256, byteLength: downloaded.byteLength };
  diagnostics.classification = organization;
  diagnostics.audit = {
    classification: await audit(admin, owner, 'NOTE_ORGANIZATION_UPDATED', 'NOTE', note.id),
    export: await audit(admin, owner, 'NOTE_MARKDOWN_EXPORTED', 'NOTE', note.id),
  };
  assert.equal(diagnostics.audit.classification.length, 1);
  assert.equal(diagnostics.audit.export.length, 1);
  savePass('员工端创建、重命名和归类，按标题／正文及文件夹标签组合检索，实际下载保存版 Markdown 与受控引用');
  actual = attachment
    ? '分类检索后下载实际Markdown。中文标题、表格、正文、受限问答引用和附件说明完整，附件原件与上传字节一致。'
    : 'Markdown下载含中文标题、表格、正文和真实问答来源记录（模拟生成），归类和正文版本独立。附件说明条件未执行。';
}

async function ownerIsolation(admin, owner, outsider) {
  const { note: originalNote } = await sourcedNote(admin, owner);
  const note = await updateNote(owner, originalNote, '所有者私有导出标题', originalNote.content + '\n\n' + table);
  for (const actor of [outsider, admin]) {
    await verifyNoExport(actor, note);
    assert.deepEqual(await call(actor, 'get', '/notes/search?' + new URLSearchParams({ q: keyword })), []);
    assert.equal((await hit(actor, 'get', notePath(note.id) + '/organization')).status(), 404);
  }
  page = await openAs(outsider, '/workspace' + notePath(note.id));
  await button(page, '全部笔记').waitFor();
  await page.getByText(/404|不存在|不可访问/).first().waitFor();
  assert.equal(await textbox(page, '笔记标题').count(), 0);
  assert.equal(await page.getByText(note.title, { exact: true }).count(), 0);
  assert.equal(await button(page, '导出 Markdown').count(), 0);
  const browserExport = await page.request.get(ui + '/api' + exportPath(note));
  track(browserExport, 'browser-other-account-export');
  assert.equal(browserExport.status(), 404);
  assert(!(await browserExport.text()).includes(note.title));
  assert(!browserExport.headers()['content-disposition']);
  await screenshot(page, 'private-note-hidden');
  diagnostics.fingerprint = await fingerprint(admin, note);
  diagnostics.deniedDidNotAuditSuccess = (await audit(admin, outsider, 'NOTE_MARKDOWN_EXPORTED', 'NOTE', note.id)).length === 0
    && (await audit(admin, admin, 'NOTE_MARKDOWN_EXPORTED', 'NOTE', note.id)).length === 0;
  assert(diagnostics.deniedDidNotAuditSuccess);
  savePass('另一员工及系统管理员使用本人的会话时均不能取得私有笔记导出，404响应与不存在的版本一致，页面不泄露标题');
  actual = '他人和系统管理员猜测现有笔记 ID 时，均得到与未知 ID 一致的 404。未返回下载头、文件名、笔记标题或正文，审计没有成功导出记录。';
}

async function specialCharacters(admin, owner) {
  const { note: initial, source } = await sourcedNote(admin, owner);
  const rawTitle = '财务，版本/核对\\计划:*?"<>|\n下一行,占位';
  const explicitLink = '[合成正文中的普通链接](/api/documents/' + source.id + ')';
  const body = '## 记录，核对\n\n- 谢绝覆盖\n- 保留换行\n\n' + table + '\n\n' + explicitLink;
  const note = await updateNote(owner, initial, rawTitle, body);
  page = await openAs(owner, '/workspace' + notePath(note.id), { width: 390, height: 844 });
  const references = [];
  page.on('request', request => {
    if (new URL(request.url()).pathname.startsWith('/api/documents/' + source.id)) references.push(request.method());
  });
  if (attachmentAcceptance) {
    diagnostics.attachments = await attachmentAcceptance.packageAndRevoke({
      page, note, admin, owner, call, hit, account, audit, screenshot, responseFor, track,
    });
    savePass('手机宽度下导出实际ZIP，按原权限包含授权原件、排除不可下载原件并隐藏撤权标题');
  }
  const downloaded = await downloadNote(page, note);
  const [heading, separator] = downloaded.markdown.split('\n', 2);
  if (diagnostics.attachments) {
    const text = attachmentAcceptance.readableText(downloaded.markdown);
    assert(!text.includes(diagnostics.attachments.maskedTitle));
    assert(!text.includes(diagnostics.attachments.maskedFilename));
  }
  assert(heading.startsWith('# '));
  assert.equal(heading.slice(2).replace(/\\(.)/g, '$1'), rawTitle.replace(/\n/g, ' '));
  assert.equal(separator, '');
  assert(downloaded.markdown.includes(table) && downloaded.markdown.includes(explicitLink));
  assert(downloaded.filename.includes('财务，版本_核对_计划_______ 下一行,占位'));
  assert(downloaded.markdown.includes('来源：' + sourceTitle));
  assert.deepEqual(references, [], 'Markdown download must not fetch browser links');
  assert.equal((await hit(owner, 'get', exportPath(initial))).status(), 409, 'Stale version must not export');
  await screenshot(page, 'mobile-special-characters');

  const before = await fingerprint(admin, note);
  await call(admin, 'put', '/documents/' + source.id + '/access', {
    version: source.version, restricted: true, userIds: [admin.user.id],
  });
  await verifyNoExport(owner, note);
  assert.equal((await hit(owner, 'get', notePath(note.id) + '/origin')).status(), 404);
  assert.equal((await hit(owner, 'get', notePath(note.id) + '/history')).status(), 404);
  assert.deepEqual(await call(owner, 'get', '/notes/search?' + new URLSearchParams({ q: keyword })), []);
  await page.getByText('笔记来源受限，正文和历史当前不可访问。', { exact: true }).waitFor();
  assert.equal(await button(page, '导出 Markdown').count(), 0);
  assert.equal(await textbox(page, '正文（Markdown）').count(), 0);
  await screenshot(page, 'revoked-origin-hidden');
  assert.deepEqual(await fingerprint(admin, note), before);
  diagnostics.fingerprint = before;
  diagnostics.export = { filename: downloaded.filename, sha256: downloaded.sha256, byteLength: downloaded.byteLength };
  diagnostics.audit = await audit(admin, owner, 'NOTE_MARKDOWN_EXPORTED', 'NOTE', note.id);
  assert.equal(diagnostics.audit.length, 1, 'Only the currently authorized version is exported');
  savePass('中文、逗号、换行及文件名特殊字符实际下载可读，普通链接按原Markdown保留；过期版本和已撤权引用拒绝下载');
  actual = attachmentAcceptance
    ? '移动端实际Markdown与ZIP可读且文件名合法。受限附件按当前阅读与下载权限过滤，撤权后包内及说明不泄露原件或隐藏标题，原笔记保持。'
    : '特殊字符文件名安全转换，中文标点、正文表格、换行和普通引用标记可读。动态权限变化后拒绝新导出，原笔记保持。受限笔记附件实物打包条件未执行。';
}

async function main() {
  const admin = await login('round139_admin', bootstrap);
  const baseline = await call(admin, 'get', '/admin/round139/baseline');
  schema = baseline.schema;
  assert.equal(schema, attachmentAcceptance ? 89 : 88);
  for (const key of ['libraries', 'documents', 'conversations', 'turns']) assert.equal(baseline[key], 0, key);
  assert.deepEqual(await call(admin, 'get', '/notes'), []);
  assert.deepEqual(await call(admin, 'get', '/note-groups'), []);
  initialEmptyBaseline = true;
  const owner = await account(admin, 'U_A');
  await startBrowser();
  if (selected === '050-01') await organize(admin, owner);
  if (selected === '050-02') await ownerIsolation(admin, owner, await account(admin, 'U_B'));
  if (selected === '050-03') await specialCharacters(admin, owner);
  assert.deepEqual(browserErrors, []);
  savePass(caseId + ' 已核对浏览器、HTTP、数据库指纹和审计');
  if (unmet.length) console.log('PARTIAL ' + caseId + ' ' + unmet.join('；'));
}

main().catch(async error => {
  failure = tidy(error);
  console.log('FAIL ' + failure);
  if (page) await screenshot(page, 'failure').catch(() => {});
}).finally(async () => {
  await browser?.close();
  await Promise.allSettled(contexts.map(context => context.dispose()));
  if (server) await new Promise(resolve => server.httpServer.close(resolve));
  fs.mkdirSync(path.join(root, 'docs/evidence'), { recursive: true });
  const status = failure ? 'failed' : 'passed';
  const formalStatus = failure ? 'failed' : unmet.length ? 'partial' : 'passed';
  const prefix = attachmentAcceptance ? 'note-attachment-acceptance-' : 'note-export-acceptance-';
  fs.writeFileSync(path.join(root, 'docs/evidence', prefix + selected + '-summary.json'), JSON.stringify({
    round: attachmentAcceptance ? 144 : 143, status,
    case: { id: caseId, status: formalStatus, actual, unmet }, recordedAt: new Date().toISOString(),
    environment: { api, ui, database: 'isolated H2 MySQL mode', schema, browser: 'Microsoft Edge', browserVersion, initialEmptyBaseline },
    syntheticOnly: true, realLanguageModel: false, languageGenerations: 0, mockGenerations,
    checks, error: failure, browserErrors, requests, screenshots, diagnostics,
  }, null, 2) + '\n');
  if (failure) process.exitCode = 1;
});
