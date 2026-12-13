// node tools/department-sharing-acceptance-e2e.cjs 051-01 (also 053, 054, 055 and cases 02/03)
// A new loopback API, in-memory H2 database and Edge context for each original case.
const assert = require('node:assert/strict');
const { createHash, randomUUID } = require('node:crypto');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const fs = require('node:fs');
const path = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { pathToFileURL } = require('node:url');

const root = path.resolve(__dirname, '..');
const local = path.join(root, '.local');
const selected = process.argv[2];
const masking = selected === 'masking';
assert(masking || /^05[1345]-0[123]$/.test(selected || ''), 'Choose masking or a TC-051, 053, 054 or 055 case');
const comments = selected.startsWith('053-');
const notifications = selected.startsWith('054-');
const leases = selected.startsWith('055-');
const round = masking ? 153 : notifications || leases ? 149 : 148;
const caseId = masking ? 'DEV-153' : 'TC-' + selected;
const run = fs.mkdtempSync(path.join(local, 'round' + round + '-' + selected + '-'));
const playwright = process.env.PLAYWRIGHT_MODULE || path.join(
  fs.readFileSync(path.join(local, 'p5-current-acceptance-path.txt'), 'utf8').trim(),
  'node_modules/playwright',
);
const { chromium, request } = require(playwright);
const bootstrap = 'Qa!' + randomUUID();
const secrets = [bootstrap];
const checks = [], browserErrors = [], screenshots = [], httpContexts = [];
const timeoutMs = 18_000;
const name = '部门共享验收专用知识库';
const folder = '不对无权限账号显示的文件夹';
const title = '部门共享验收原文';
const body = masking ? '联系 13800138000' : '部门共享验收正文，只有被授权的读者可以查看。';
let java, javaPort, serverLog = '', launchError, logStream, preview, browser, api, ui, baseline, failure, browserVersion;
let frontendEntrypointSha256, adminEntrypointSha256;

const digest = value => createHash('sha256').update(value).digest('hex');
const tidy = error => secrets.reduce((value, secret) =>
  value.split(secret).join('[redacted]'), String(error?.stack || error)).slice(0, 3200);
const button = (within, name) => within.getByRole('button', { name, exact: true });
const pass = name => { checks.push({ name, status: 'passed' }); console.log('PASS ' + name); };

function javaClasspath() {
  const report = path.join(root, 'backend/target/surefire-reports/TEST-cn.zhixu.knowledge.' +
    (masking ? 'SensitiveOutputTest' : 'WorkspaceSignalsTest') + '.xml');
  const xml = fs.readFileSync(report, 'utf8');
  const value = xml.match(/<property name="java\.class\.path" value="([^"]+)"/u)?.[1];
  assert(value && value.includes('h2-') && value.includes('test-classes'), 'Run Maven test compilation before the fixture');
  return value.replace(/&(amp|quot|apos|lt|gt);/g, (_, entity) =>
    ({ amp: '&', quot: '"', apos: "'", lt: '<', gt: '>' })[entity]);
}

async function startApi() {
  const env = Object.fromEntries(['SystemRoot', 'SystemDrive', 'WINDIR', 'PATH', 'TEMP', 'TMP', 'USERPROFILE', 'HOME']
    .filter(name => process.env[name]).map(name => [name, process.env[name]]));
  logStream = fs.createWriteStream(path.join(run, 'backend.log'), { flags: 'wx' });
  const executable = process.env.JAVA_HOME
    ? path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java') : 'java';
  java = spawn(executable, ['-cp', javaClasspath(), 'cn.zhixu.knowledge.KnowledgeApplication'], {
    cwd: run, stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true,
    env: {
      ...env,
      SPRING_CONFIG_IMPORT: 'optional:file:round148-empty.properties',
      SPRING_PROFILES_ACTIVE: 'test,round145-fixture',
      SERVER_ADDRESS: '127.0.0.1', SERVER_PORT: '0',
      SPRING_DATASOURCE_URL: 'jdbc:h2:mem:round145;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;TIME ZONE=UTC',
      SPRING_DATASOURCE_USERNAME: 'sa', SPRING_DATASOURCE_PASSWORD: '',
      SPRING_FLYWAY_USER: 'sa', SPRING_FLYWAY_PASSWORD: '',
      KNOWLEDGE_BOOTSTRAP_USERNAME: 'round145_admin', KNOWLEDGE_BOOTSTRAP_PASSWORD: bootstrap,
      KNOWLEDGE_TASKS_ENABLED: 'false', KNOWLEDGE_STORAGE_ROOT: path.join(run, 'objects'),
      KNOWLEDGE_ANSWER_PROVIDER: 'mock', KNOWLEDGE_ANSWER_MANAGEMENT_ENABLED: 'false',
      KNOWLEDGE_ANSWER_QUERY_REWRITE_ENABLED: 'false', KNOWLEDGE_EMBEDDING_API_KEY: '',
      KNOWLEDGE_WRITING_ENABLED: 'false',
      KNOWLEDGE_MASK_ENABLED: String(masking),
    },
  });
  java.on('error', error => { launchError = error; });
  function output(chunk) {
    logStream.write(chunk);
    serverLog = (serverLog + chunk.toString()).slice(-12_000);
    const port = serverLog.match(/Tomcat started on port (\d+) \(/)?.[1];
    if (port) javaPort = Number(port);
  }
  java.stdout.on('data', output);
  java.stderr.on('data', output);
  const deadline = Date.now() + 45_000;
  while (Date.now() < deadline && java.exitCode === null) {
    if (launchError) throw launchError;
    if (javaPort) {
      const origin = 'http://127.0.0.1:' + javaPort;
      const healthy = await fetch(origin + '/actuator/health', { signal: AbortSignal.timeout(2_000) })
        .then(response => response.ok).catch(() => false);
      if (healthy) { api = origin; return; }
    }
    await delay(300);
  }
  throw new Error('Disposable API failed to start; see private backend.log in ' + run);
}

async function newRequestContext() {
  const http = await request.newContext({ baseURL: api });
  httpContexts.push(http);
  return http;
}

async function csrf(http) {
  const response = await http.get('/api/auth/csrf');
  assert.equal(response.status(), 200);
  const token = await response.json();
  return { [token.headerName]: token.token };
}

async function login(username, password) {
  const http = await newRequestContext();
  const result = await http.post('/api/auth/login', { headers: await csrf(http), form: { username, password } });
  assert.equal(result.status(), 200, 'Synthetic account can sign in');
  const actor = { http, csrf: await csrf(http), username };
  actor.user = await call(actor, 'get', '/auth/me');
  return actor;
}

function hit(actor, method, route, data) {
  return actor.http[method]('/api' + route, {
    headers: actor.csrf, ...(data === undefined ? {} : { data }), timeout: timeoutMs,
  });
}

async function call(actor, method, route, data, expected = 200) {
  const response = await hit(actor, method, route, data);
  assert.equal(response.status(), expected, method + ' ' + route + ': ' + (response.status() >= 400 ? await response.text() : ''));
  const text = await response.text();
  return text ? JSON.parse(text) : null;
}

async function account(admin, username, departmentId) {
  const initial = 'Init!' + randomUUID(), password = 'Use!' + randomUUID();
  secrets.push(initial, password);
  const displayName = username + ' 验收员工';
  await call(admin, 'post', '/admin/users', { username, password: initial, displayName, departmentId });
  const actor = await login(username, initial);
  await call(actor, 'post', '/auth/password', { currentPassword: initial, newPassword: password });
  return login(username, password);
}

async function startBrowser() {
  const frontend = path.join(root, 'frontend');
  frontendEntrypointSha256 = digest(fs.readFileSync(path.join(frontend, 'dist/workspace.html')));
  adminEntrypointSha256 = digest(fs.readFileSync(path.join(frontend, 'dist/index.html')));
  const { preview: startPreview } = await import(pathToFileURL(path.join(frontend, 'node_modules/vite/dist/node/index.js')));
  process.chdir(frontend);
  process.env.KNOWLEDGE_API_TARGET = api;
  preview = await startPreview({ root: frontend, preview: { host: '127.0.0.1', port: 0, strictPort: true } });
  ui = 'http://127.0.0.1:' + preview.httpServer.address().port;
  browser = await chromium.launch({ channel: 'msedge', headless: true });
  browserVersion = browser.version();
}

async function openAs(actor, routePath, width = 1440) {
  const context = await browser.newContext({
    ...(actor ? { storageState: await actor.http.storageState() } : {}),
    viewport: { width, height: width === 390 ? 844 : 960 }, serviceWorkers: 'block',
  });
  const page = await context.newPage();
  page.setDefaultTimeout(timeoutMs);
  page.on('pageerror', error => browserErrors.push(tidy(error)));
  await context.route('**/*', route => new URL(route.request().url()).origin === ui ? route.continue() : route.abort());
  await page.goto(ui + routePath);
  return page;
}

async function screenshot(page, label) {
  const filename = caseId + '-' + label + '.png';
  await page.screenshot({ path: path.join(run, filename), animations: 'disabled' });
  screenshots.push(filename);
}

async function seed(admin) {
  const department = async (code, name, parentId) => {
    await call(admin, 'post', '/admin/departments', { code, name, parentId });
    return (await call(admin, 'get', '/admin/departments')).find(row => row.code === code);
  };
  const team = await department('D51-PARENT', '部署验收研发部');
  const child = await department('D51-CHILD', '部署验收下属组', team.id);
  const outsider = await department('D51-OUTSIDE', '部署验收外部部');
  const member = await account(admin, 'dept51_member', team.id);
  const junior = await account(admin, 'dept51_junior', child.id);
  const unshared = await account(admin, 'dept51_unshared', outsider.id);
  const editor = await account(admin, 'dept51_uploader', undefined);
  const library = (await call(admin, 'post', '/libraries', {
    name, description: '隔离部门共享内部演练', libraryType: 'ENTERPRISE', visibility: 'EXPLICIT_MEMBERS',
  })).id;
  const lib = '/libraries/' + library;
  await call(admin, 'put', lib + '/members', { userId: editor.user.id, role: 'EDITOR', canDownload: true });
  const uploaded = await editor.http.post('/api' + lib + '/documents', {
    headers: editor.csrf,
    multipart: { file: { name: title + '.txt', mimeType: 'text/plain', buffer: Buffer.from(body, 'utf8') } },
  });
  assert.equal(uploaded.status(), 200);
  const id = (await uploaded.json()).id;
  const doc = '/documents/' + id;
  const draft = await call(editor, 'get', doc);
  assert.equal(draft.parseState, 'READY');
  await call(editor, 'post', doc + '/transition', { action: 'submit', version: draft.version });
  const pending = await call(admin, 'get', doc);
  await call(admin, 'post', doc + '/transition', { action: 'approve', version: pending.version });
  const published = await call(admin, 'get', doc);
  assert.equal(published.status, 'PUBLISHED');
  assert.equal(published.content.trim(), masking ? '联系 138＊＊＊＊8000' : body);
  const collection = await call(admin, 'post', lib + '/folders', { name: folder, version: 0 });
  assert((await call(admin, 'get', lib + '/folders')).some(row => row.id === collection.id && row.name === folder));
  assert.equal((await call(admin, 'get', '/statistics/assets?libraryId=' + library)).published, 1);
  assert.equal((await call(admin, 'get', lib + '/department-shares')).grants.length, 0);
  return { admin, team, child, outsider, member, junior, unshared, editor, library, lib, id, doc, dir: lib + '/department-shares',
    bookmark: '/workspace/documents/' + id };
}

async function directory(ctx) {
  return call(ctx.admin, 'get', ctx.dir);
}

async function saveShare(ctx, attrs) {
  await call(ctx.admin, 'put', ctx.dir, {
    departmentId: ctx.team.id, role: 'READER', canDownload: false,
    version: (await directory(ctx)).version, ...attrs,
  });
}

async function verifyAbsent(actor, route, method = 'get', expected = 404) {
  const response = await hit(actor, method, route);
  assert.equal(response.status(), expected, method + ' ' + route);
  const text = await response.text();
  for (const value of [name, folder, title, body])
    assert(!text.includes(value), 'Restricted fixture text is absent on ' + route);
}

async function canRead(ctx, actor, expectedRole = 'READER', download = false) {
  const rows = (await call(actor, 'get', '/libraries')).filter(row => row.id === ctx.library);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].memberRole, expectedRole);
  assert.equal(rows[0].canDownload, download);
  assert.equal((await call(actor, 'get', ctx.doc)).content.trim(), body);
  assert((await call(actor, 'get', ctx.lib + '/folders')).some(value => value.name === folder));
  const results = await call(actor, 'get', '/search/fulltext?' + new URLSearchParams({ libraryId: ctx.library, mode: 'exact', q: title }));
  assert.equal(results.items[0]?.id, ctx.id);
  const original = await hit(actor, 'post', ctx.doc + '/download');
  assert.equal(original.status(), download ? 200 : 403);
  if (download) assert.equal(digest(await original.body()), digest(body));
}

async function controlDialog(ctx, width = 1440) {
  const page = await openAs(ctx.admin, '/admin');
  const nav = page.getByRole('navigation', { name: '主导航', exact: true });
  await button(nav, '知识库').click();
  await page.getByRole('button', { name: new RegExp(name) }).click();
  await button(page, '部门共享').click();
  const dialog = page.getByRole('dialog', { name: '知识库部门共享', exact: true });
  await dialog.waitFor();
  if (width === 390) await page.setViewportSize({ width, height: 844 });
  return { page, dialog };
}

async function caseNormal(ctx) {
  await verifyAbsent(ctx.member, ctx.doc);
  const { page, dialog } = await controlDialog(ctx);
  await button(dialog, '添加部门').click();
  const select = dialog.getByRole('combobox', { name: '共享部门', exact: true });
  await select.click();
  await page.locator('.ant-select-dropdown:visible .ant-select-item-option').filter({ hasText: ctx.team.name }).click();
  assert.equal(await dialog.getByRole('checkbox', { name: '包含下级部门', exact: true }).isChecked(), false);
  await button(dialog, '保存共享').click();
  await dialog.getByText('仅本部门', { exact: true }).waitFor();
  const grant = (await directory(ctx)).grants.find(item => item.departmentId === ctx.team.id);
  assert.equal(grant.role, 'READER');
  assert.equal(grant.includeDescendants, false);
  await canRead(ctx, ctx.member);
  await verifyAbsent(ctx.junior, ctx.doc);
  const illegalEdit = await hit(ctx.member, 'post', ctx.lib + '/folders', { name: '读者不能写入的文件夹', version: 0 });
  assert.equal(illegalEdit.status(), 403);
  assert(!(await call(ctx.admin, 'get', ctx.lib + '/folders')).some(x => x.name === '读者不能写入的文件夹'));
  const reader = await openAs(ctx.member, ctx.bookmark);
  await reader.getByRole('heading', { name: title, exact: true }).waitFor();
  const readerText = reader.locator('.source-text');
  await readerText.waitFor();
  assert.equal((await readerText.textContent()).trim(), body);
  await screenshot(page, 'direct-department');
  await screenshot(reader, 'authorized-reader');
  pass('管理员在网页给直属部门授予只读后，成员可检索、浏览目录并阅读原文，编辑和下载受到限制；下属部门尚未获得该授权');
  await saveShare(ctx, { role: 'EDITOR', canDownload: true });
  await canRead(ctx, ctx.member, 'EDITOR', true);
  const edited = await call(ctx.member, 'post', ctx.lib + '/folders', { name: '可由编辑成员创建的验收目录', version: 0 });
  assert((await call(ctx.admin, 'get', ctx.lib + '/folders')).some(row => row.id === edited.id));
  await call(ctx.admin, 'put', ctx.lib + '/members',
    { userId: ctx.member.user.id, role: 'READER', canDownload: false });
  await canRead(ctx, ctx.member);
  await call(ctx.admin, 'delete', ctx.lib + '/members/' + ctx.member.user.id);
  await canRead(ctx, ctx.member, 'EDITOR', true);
  const audit = await call(ctx.admin, 'get', '/admin/audit');
  const events = audit.filter(x => x.resourceId === ctx.library + ':' + ctx.team.id);
  assert(events.some(x => x.action === 'DEPARTMENT_SHARE_GRANTED_READER'));
  assert(events.some(x => x.action === 'DEPARTMENT_SHARE_GRANTED_EDITOR'));
  pass('编辑与独立下载授权即时生效；显式个人读者权限优先，库列表只返回一条，授权操作产生审计');
}

async function caseDenied(ctx) {
  await saveShare(ctx);
  await canRead(ctx, ctx.member);
  const anon = { http: await newRequestContext(), csrf: {} };
  const routes = [ctx.lib + '/documents', ctx.lib + '/folders', '/statistics/assets?libraryId=' + ctx.library, ctx.doc];
  for (const route of routes) {
    await verifyAbsent(ctx.unshared, route);
    await verifyAbsent(anon, route, 'get', 401);
  }
  await verifyAbsent(ctx.unshared, ctx.dir, 'get', 403);
  const unscoped = await call(ctx.unshared, 'get', '/search/fulltext?mode=exact&q=' + encodeURIComponent(title));
  assert.equal(unscoped.total, 0);
  assert.equal(unscoped.items.length, 0);
  assert(!(await call(ctx.unshared, 'get', '/libraries')).some(row => row.id === ctx.library));
  const totals = await call(ctx.unshared, 'get', '/statistics/assets');
  assert.equal(totals.libraries, 0);
  assert.equal(totals.documents, 0);
  const restricted = await openAs(ctx.unshared, ctx.bookmark, 390);
  await revokedReader(restricted);
  const anonymous = await openAs(null, ctx.bookmark);
  await button(anonymous, '登录').waitFor();
  assert.equal(await anonymous.getByRole('heading', { name: title, exact: true }).count(), 0);
  await screenshot(restricted, 'outside-authorization');
  await screenshot(anonymous, 'sign-in-wall');
  pass('外部门员工和匿名会话在真实接口与页面均无法取得受控原文、库目录及统计；无范围搜索也不显示资料');
}

async function revokedReader(page) {
  await page.locator('.inline-reader [role=alert]').waitFor();
  assert.equal(await page.getByRole('heading', { name: title, exact: true }).count(), 0);
  assert.equal(await page.locator('.source-text').count(), 0);
}

async function caseRevoke(ctx) {
  await saveShare(ctx);
  await canRead(ctx, ctx.member);
  await verifyAbsent(ctx.junior, ctx.doc);
  const { page, dialog } = await controlDialog(ctx, 390);
  await dialog.getByRole('button', { name: /^编\s*辑$/ }).click();
  await dialog.getByRole('checkbox', { name: '包含下级部门', exact: true }).check();
  await button(dialog, '保存共享').click();
  const confirmation = page.getByRole('dialog', { name: '共享给本部门及下级部门？', exact: true });
  await confirmation.waitFor();
  await button(confirmation, '确认保存').click();
  await dialog.getByText('本部门及下级', { exact: true }).waitFor();
  assert.equal((await directory(ctx)).grants[0].includeDescendants, true);
  await canRead(ctx, ctx.junior);
  await saveShare(ctx);
  assert.equal((await directory(ctx)).grants[0].includeDescendants, true, 'Older API callers preserve the saved scope');
  await canRead(ctx, ctx.junior);
  const box = await dialog.boundingBox();
  assert(box && box.x >= 0 && box.x + box.width <= 391);
  await screenshot(page, 'descendant-opt-in-mobile');
  pass('手机宽度可显式确认包含下级部门，直属与下级员工获得权限，旧版请求未扩大或缩小已选范围');

  const original = await openAs(ctx.member, ctx.bookmark);
  await original.getByRole('heading', { name: title, exact: true }).waitFor();
  const member = (await call(ctx.admin, 'get', '/admin/users')).find(item => item.id === ctx.member.user.id);
  const profile = Object.fromEntries(Object.entries(member).map(([key, value]) => [key.toLowerCase(), value]));
  assert.equal(typeof profile.displayname, 'string');
  assert(Number.isSafeInteger(profile.profileversion));
  await call(ctx.admin, 'put', '/admin/users/' + member.id,
    { displayName: profile.displayname, departmentId: ctx.outsider.id, version: profile.profileversion });
  await revokedReader(original);
  await original.reload();
  await revokedReader(original);
  for (const path of [ctx.doc, ctx.doc + '/versions', ctx.doc + '/versions/1/source', ctx.lib + '/folders',
    '/search/fulltext?libraryId=' + ctx.library + '&q=' + encodeURIComponent(title)]) {
    await verifyAbsent(ctx.member, path);
  }
  await verifyAbsent(ctx.member, ctx.doc + '/download', 'post');
  await screenshot(original, 'historical-link-after-move');
  pass('员工调出部门后，原登录会话的打开页面隐藏旧正文，刷新收藏地址、访问历史版本或原件时继续按当前权限拒绝');

  const reparent = async parentId => {
    const current = (await call(ctx.admin, 'get', '/admin/departments')).find(x => x.id === ctx.child.id);
    await call(ctx.admin, 'put', '/admin/departments/' + current.id,
      { code: current.code, name: current.name, parentId, version: current.version });
  };
  await reparent(ctx.outsider.id);
  await verifyAbsent(ctx.junior, ctx.doc);
  await reparent(ctx.team.id);
  await canRead(ctx, ctx.junior);
  // The legacy API update above advanced the library's version. Reopen to read the current receipt.
  const { page: freshPage, dialog: freshDialog } = await controlDialog(ctx);
  await freshDialog.getByRole('button', { name: /^撤\s*销$/ }).click();
  await freshPage.locator('.ant-popover:visible').getByRole('button', { name: /^撤\s*销$/ }).click();
  await freshDialog.getByText('尚未共享给部门').waitFor();
  assert.equal((await directory(ctx)).grants.length, 0);
  await verifyAbsent(ctx.junior, ctx.doc);
  const audit = await call(ctx.admin, 'get', '/admin/audit');
  assert(audit.some(x => x.action === 'DEPARTMENT_SHARE_REVOKED'
    && x.resourceId === ctx.library + ':' + ctx.team.id));
  pass('子部门调整层级即时重新计算来源权限；撤销整条共享后原会话失权，审计记录准确');
}

async function main() {
  await startApi();
  const admin = await login('round145_admin', bootstrap);
  baseline = await call(admin, 'get', '/admin/round145/baseline');
  assert.deepEqual(baseline, { schema: 93, notes: 0, users: 1, libraries: 0, writingCalls: 0 });
  const ctx = await seed(admin);
  await startBrowser();
  const helpers = { ...ctx, selected, caseId, call, hit, login, account, openAs, button, screenshot, pass,
    title, body, name, delay, ui, browser, secrets };
  if (masking) await require('./sensitive-output-e2e.cjs')(helpers);
  else if (notifications) await require('./workspace-notifications-acceptance-e2e.cjs')(helpers);
  else if (leases) await require('./edit-lease-acceptance-e2e.cjs')(helpers);
  else if (comments) await require('./document-comments-acceptance-e2e.cjs')(
    selected, { ...ctx, call, openAs, button, screenshot, pass, title });
  else if (selected === '051-01') await caseNormal(ctx);
  else if (selected === '051-02') await caseDenied(ctx);
  else await caseRevoke(ctx);
  assert.deepEqual(browserErrors, []);
}

async function stop() {
  await browser?.close();
  await Promise.all(httpContexts.map(context => context.dispose()));
  await preview?.close();
  if (java?.pid && java.exitCode === null && java.signalCode === null) {
    const closed = once(java, 'close').catch(() => {});
    java.kill();
    await Promise.race([closed, delay(5_000)]);
    assert(java.exitCode !== null || java.signalCode !== null, 'Owned Java fixture failed to stop');
  }
  if (logStream) await new Promise(resolve => logStream.end(resolve));
}

main().catch(error => {
  failure = tidy(error);
  console.error('FAIL ' + failure);
}).finally(async () => {
  try {
    await stop();
  } catch (error) {
    failure ??= tidy(error);
    console.error('FAIL cleanup ' + failure);
  }
  const series = { '051': 'department-sharing', '053': 'document-comments',
    '054': 'workspace-notifications', '055': 'edit-lease' }[selected.slice(0, 3)];
  const destination = path.join(root, 'docs/evidence', masking ? 'sensitive-output-dev-summary.json' :
    series + '-acceptance-' + selected + '-summary.json');
  const status = failure ? 'failed' : 'passed';
  const result = {
    round, recordedAt: new Date().toISOString(), status,
    case: { id: caseId, status, actual: checks.map(check => check.name).join('。'), unmet: [] },
    environment: {
      database: 'isolated H2 MySQL mode', schema: baseline?.schema, initialEmptyBaseline: baseline?.users === 1 && !baseline.libraries,
      browser: 'Microsoft Edge', browserVersion, frontendEntrypointSha256, adminEntrypointSha256,
    },
    syntheticOnly: true, realLanguageModel: false, languageGenerations: 0,
    checks, browserErrors, screenshots, ...(failure ? { error: failure } : {}),
  };
  fs.mkdirSync(path.dirname(destination), { recursive: true });
  fs.writeFileSync(destination, JSON.stringify(result, null, 2) + '\n');
  console.log('EVIDENCE ' + path.relative(root, destination));
  console.log('PRIVATE RUN ' + run);
  if (failure) process.exitCode = 1;
});
