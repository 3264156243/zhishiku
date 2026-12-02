// Run one formal case per freshly restarted isolated H2 fixture. No production data.
// node tools/search-assistance-acceptance-e2e.cjs <private .local run directory> [1|2|3]
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const { pathToFileURL } = require('node:url');

const root = path.resolve(__dirname, '..');
assert(process.argv[2], 'Supply the isolated private fixture directory');
const run = path.resolve(process.argv[2]);
assert(run.startsWith(path.join(root, '.local') + path.sep), 'Fixture directory must stay inside .local');
const caseNumber = process.argv[3] || '1';
assert(['1', '2', '3'].includes(caseNumber), 'Case must be 1, 2 or 3; restart the fixture between cases');
const caseId = 'TC-035-0' + caseNumber;
const modules = process.env.PLAYWRIGHT_MODULE || path.join(
  fs.readFileSync(path.join(root, '.local/p5-current-acceptance-path.txt'), 'utf8').trim(), 'node_modules/playwright');
const { chromium, request } = require(modules);
const api = 'http://127.0.0.1:18102';
const ui = 'http://127.0.0.1:4197';
const bootstrap = fs.readFileSync(path.join(run, 'bootstrap.txt'), 'utf8').trim();
assert(bootstrap, 'Missing fixture bootstrap password');
const secrets = [bootstrap], contexts = [], checks = [], browserErrors = [], network = [];
const formal = { id: caseId, status: 'not_executed' };
let browser, server, page, failure, browserVersion, initialEmptyBaseline = false;
const button = (scope, name) => scope.getByRole('button', { name, exact: typeof name === 'string' });
const clean = error => secrets.reduce((text, secret) => text.replaceAll(secret, '[redacted]'), String(error.stack || error)).slice(0, 3500);
const note = (name, detail = {}) => { checks.push({ name, status: 'passed', ...detail }); console.log('PASS ' + name); };
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

async function response(actor, method, route, data) {
  return actor.http[method]('/api' + route, { headers: actor.headers, ...(data === undefined ? {} : { data }) });
}
async function call(actor, method, route, data, expected = 200) {
  const result = await response(actor, method, route, data);
  assert.equal(result.status(), expected, method + ' ' + route);
  const text = await result.text();
  return text && result.ok() ? JSON.parse(text) : null;
}
async function login(username, password) {
  const http = await request.newContext({ baseURL: api });
  contexts.push(http);
  async function csrf() {
    const result = await http.get('/api/auth/csrf');
    assert.equal(result.status(), 200);
    const token = await result.json();
    return { [token.headerName]: token.token };
  }
  const result = await http.post('/api/auth/login', { form: { username, password }, headers: await csrf() });
  assert.equal(result.status(), 200, 'fixture login');
  const actor = { http, username, password, headers: await csrf() };
  actor.user = await call(actor, 'get', '/auth/me');
  return actor;
}
async function account(owner, username) {
  const initial = 'Init!' + randomUUID(), password = 'Use!' + randomUUID();
  secrets.push(initial, password);
  await call(owner, 'post', '/admin/users', { username, password: initial, displayName: username });
  const actor = await login(username, initial);
  await call(actor, 'post', '/auth/password', { currentPassword: initial, newPassword: password });
  return login(username, password);
}
async function publish(owner, author, library, title, content) {
  const uploaded = await author.http.post('/api/libraries/' + library + '/documents', {
    headers: author.headers,
    multipart: { file: { name: title + '.md', mimeType: 'text/markdown', buffer: Buffer.from('# ' + title + '\n\n' + content) } },
  });
  assert.equal(uploaded.status(), 200, 'synthetic upload');
  const { id } = await uploaded.json();
  let doc;
  for (let attempt = 0; attempt < 120; attempt++) {
    doc = await call(author, 'get', '/documents/' + id);
    if (doc.parseState === 'READY') break;
    assert.notEqual(doc.parseState, 'FAILED', 'fixture parser');
    await delay(100);
  }
  assert.equal(doc.parseState, 'READY');
  await call(author, 'post', '/documents/' + id + '/transition', { version: doc.version, action: 'submit' });
  doc = await call(owner, 'get', '/documents/' + id);
  await call(owner, 'post', '/documents/' + id + '/transition', { version: doc.version, action: 'approve' });
  return call(owner, 'get', '/documents/' + id);
}
function suggestionUrl(query, ids = []) {
  const params = new URLSearchParams({ q: query });
  if (ids.length) params.set('libraryIds', ids.join(','));
  return '/search/suggestions?' + params;
}
function assertSuggestionShape(items) {
  assert(Array.isArray(items));
  assert(items.length <= 5);
  for (const item of items) {
    assert.equal(typeof item.query, 'string');
    assert(['TITLE', 'SIMILAR_TITLE'].includes(item.kind));
    assert.deepEqual(Object.keys(item).sort(), ['kind', 'query']);
  }
}
async function suggestions(reader, query, ids) {
  const items = await call(reader, 'get', suggestionUrl(query, ids));
  assertSuggestionShape(items);
  return items;
}
async function waitSuggestion(query, action) {
  const pending = page.waitForResponse(result => {
    const url = new URL(result.url());
    return url.pathname === '/api/search/suggestions' && url.searchParams.get('q') === query && result.request().method() === 'GET';
  });
  await action();
  const result = await pending;
  assert.equal(result.status(), 200);
  return result.json();
}
async function quickSearch() {
  await button(page, '企业搜索').click();
  const field = page.getByLabel('即时搜索关键字', { exact: true });
  await field.waitFor();
  return field;
}
async function closeQuick() {
  const panel = page.getByRole('dialog', { name: '快捷搜索', exact: true });
  await button(panel, '关闭').click();
  await panel.waitFor({ state: 'hidden' });
}
async function searchPage(query, mode = 'fulltext') {
  await page.goto(ui + '/workspace/search');
  const field = page.getByLabel('搜索关键字', { exact: true });
  await field.fill(query);
  const details = page.locator('details.search-filter');
  if (!(await details.getAttribute('open'))) await details.locator('summary').click();
  await page.getByLabel('匹配方式', { exact: true }).selectOption(mode);
  return field;
}
async function selectScope(name) {
  await page.locator('.scope-root .scope-pill').click();
  const popup = page.locator('.scope-popup');
  await popup.getByRole('checkbox', { name, exact: true }).check();
  await page.keyboard.press('Escape');
}
async function screenshot(name) {
  await page.screenshot({ path: path.join(run, 'search-assistance-' + caseNumber + '-' + name + '.png'), animations: 'disabled' });
}
async function expectNoSuggestions() {
  assert.equal(await page.getByRole('button', { name: /^建议搜索：/ }).count(), 0);
}
async function counters(owner, libraryId) {
  const from = new Date(Date.now() - 3600000).toISOString(), until = new Date(Date.now() + 3600000).toISOString();
  const [usage, ledger] = await Promise.all([
    call(owner, 'get', '/statistics/usage?libraryId=' + libraryId + '&days=7'),
    call(owner, 'get', '/admin/model-usage?' + new URLSearchParams({ from, until, libraryId: String(libraryId) })),
  ]);
  return { searches: usage.searches, zeroResults: usage.zeroResults, questions: usage.questions, modelCalls: ledger.summary.calls };
}

async function formalCase(reader, docs) {
  formal.status = 'running';
  if (caseNumber === '1') {
    const field = await quickSearch();
    const items = await waitSuggestion('差旅', () => field.fill('差旅'));
    assertSuggestionShape(items);
    assert(items.some(item => item.query === docs.travel.title && item.kind === 'TITLE'));
    const result = page.waitForResponse(r => new URL(r.url()).pathname === '/api/search/fulltext' && new URL(r.url()).searchParams.get('q') === docs.travel.title);
    await button(page, '建议搜索：' + docs.travel.title).click();
    const found = await (await result).json();
    assert(found.items.some(item => item.id === docs.travel.id));
    await page.locator('button.search-result').filter({ hasText: docs.travel.title }).first().waitFor();
    await screenshot('authorized-selection');
    formal.actual = 'R_A输入差旅获得授权标题建议，选择后发起同标题查询并显示D_TRAVEL。';
  } else if (caseNumber === '2') {
    const field = await quickSearch();
    const items = await waitSuggestion('并购', () => field.fill('并购'));
    assertSuggestionShape(items);
    assert.deepEqual(items, []);
    await expectNoSuggestions();
    const panel = page.getByRole('dialog');
    await panel.getByText('暂无标题匹配，按回车搜索正文', { exact: true }).waitFor();
    const visible = await panel.innerText();
    assert(!visible.includes(docs.secret.title) && !visible.includes(docs.merger.title));
    assert(!visible.includes('隐藏哨兵') && !/\d+\s*(份|条).*(资料|结果)/.test(visible));
    const probe = await suggestions(reader, '并购', []);
    assert.deepEqual(probe, []);
    await screenshot('restricted-prefix');
    formal.actual = '同库文档ACL收紧和无权B库标题均不参与建议，接口无摘要或计数且浮层没有隐藏标题、正文或命中数。';
  } else {
    const absent = '量子萤火珊瑚七十九不存在';
    const field = await quickSearch();
    await waitSuggestion(absent, () => field.fill(absent));
    await expectNoSuggestions();
    const pending = page.waitForResponse(r => new URL(r.url()).pathname === '/api/search/fulltext' && new URL(r.url()).searchParams.get('q') === absent);
    await button(page, '完整搜索').click();
    const result = await (await pending).json();
    assert.equal(result.total, 0);
    await page.getByText('未找到匹配的资料。', { exact: true }).waitFor();
    await button(page, '清除筛选').waitFor();
    const input = page.getByLabel('搜索关键字', { exact: true });
    for (let length = absent.length - 1; length >= 0; length--) await input.fill(absent.slice(0, length));
    assert.equal(await input.inputValue(), '');
    await expectNoSuggestions();
    await screenshot('empty-guidance');
    assert.deepEqual(browserErrors, []);
    formal.actual = '无结果查询显示修改关键词/筛选引导及清除筛选入口，连续删除至空后无建议且浏览器没有未处理异常。';
  }
  formal.status = 'passed';
  note(caseId + ' 原始验收场景通过');
}

async function developmentChecks(owner, author, reader, libraries, docs) {
  const [a, b] = libraries;
  const near = await suggestions(reader, '差旅报肖', [a.id]);
  assert(near.some(item => item.query === docs.travel.title && item.kind === 'SIMILAR_TITLE'));
  assert.deepEqual(await suggestions(reader, '年度总吉', [a.id]), []);
  assert.deepEqual(await suggestions(reader, '并购密今', [a.id]), []);
  assert.deepEqual(await suggestions(reader, '', [a.id]), []);
  note('近似标题仅从当前授权范围产生，空词返回空建议');

  // Hold a real request, let a newer request complete, then deliver the stale response.
  await page.goto(ui + '/workspace/search');
  const field = await quickSearch();
  for (const newer of ['量子珊瑚不存在', '']) {
    let release, arrived;
    const gate = new Promise(resolve => { release = resolve; });
    const intercepted = new Promise(resolve => { arrived = resolve; });
    const handler = async route => {
      if (new URL(route.request().url()).searchParams.get('q') !== '差旅') return route.continue();
      arrived();
      const result = await route.fetch().catch(() => null);
      await gate;
      if (result) await route.fulfill({ response: result }).catch(() => {});
      else await route.abort().catch(() => {});
    };
    await page.route('**/api/search/suggestions?**', handler);
    await field.fill('差旅');
    await Promise.race([intercepted, delay(10000).then(() => { throw new Error('suggestion race request not intercepted'); })]);
    if (newer) await waitSuggestion(newer, () => field.fill(newer));
    else await field.fill('');
    release();
    await expectNoSuggestions();
    await page.unroute('**/api/search/suggestions?**', handler);
    await delay(100);
    await expectNoSuggestions();
  }
  await closeQuick();
  note('迟到建议不能覆盖新输入或清空状态');

  await call(owner, 'put', '/libraries/' + b.id + '/members', { userId: reader.user.id, role: 'READER', canDownload: false });
  await call(reader, 'delete', '/search/history', undefined, 204);
  for (const mode of ['fulltext', 'exact', 'semantic', 'hybrid']) {
    await searchPage('年度总结', mode);
    await selectScope(b.name);
    const before = await counters(owner, b.id);
    const endpoint = ['semantic', 'hybrid'].includes(mode) ? '/api/search/retrieval' : '/api/search/fulltext';
    const pending = page.waitForResponse(r => {
      const url = new URL(r.url());
      if (url.pathname !== endpoint || r.request().method() !== (endpoint.endsWith('retrieval') ? 'POST' : 'GET')) return false;
      return endpoint.endsWith('retrieval')
        ? r.request().postDataJSON().q === '年度总结' && r.request().postDataJSON().method === mode
        : url.searchParams.get('q') === '年度总结' && (url.searchParams.get('mode') || 'fulltext') === mode;
    });
    await button(page, '搜索').click();
    const result = await pending;
    assert.equal(result.status(), 200);
    const body = await result.json();
    assert(body.items.some(item => item.id === docs.annual.id));
    if (endpoint.endsWith('retrieval')) {
      assert.equal(body.requestedMode, mode);
      assert.equal(body.effectiveMode, 'fulltext');
      assert.equal(body.fallbackReason, 'SCOPE_NOT_APPROVED');
      assert.equal(body.vectorAttempted, false);
      await page.locator('[data-search-execution]').getByText(/所选知识库尚未启用向量检索/).waitFor();
      assert.match(result.request().headers()['x-statistics-request-id'] || '', /^[0-9a-f-]{36}$/i);
      const countBefore = network.filter(item => item.path === '/api/search/retrieval').length;
      const verify = await page.waitForResponse(r => new URL(r.url()).pathname === '/api/search/retrieval/verify', { timeout: 12000 });
      assert.equal(verify.status(), 204);
      assert.equal(network.filter(item => item.path === '/api/search/retrieval').length, countBefore);
      const verification = verify.request().postDataJSON();
      assert.deepEqual(verification.libraryIds, [b.id]);
      assert(Object.keys(verification.versions).includes(String(docs.annual.id)));
      assert.deepEqual(await counters(owner, b.id), { ...before, searches: before.searches + 1 });
    }
    const annualResult = page.locator('button.search-result').filter({ hasText: docs.annual.title }).first();
    await annualResult.waitFor();
    if (['semantic', 'hybrid'].includes(mode)) {
      const requests = network.filter(item => item.path === '/api/search/retrieval').length;
      await annualResult.click();
      const readerPanel = page.getByRole('dialog', { name: '原文阅读', exact: true });
      await readerPanel.locator('.source-viewer').waitFor();
      await button(readerPanel, '返回来源').click();
      await page.waitForResponse(r => new URL(r.url()).pathname === '/api/search/retrieval/verify', { timeout: 12000 });
      assert.equal(network.filter(item => item.path === '/api/search/retrieval').length, requests, 'closing the reader must not repeat vector/retrieval requests');
    }
  }
  const history = await call(reader, 'get', '/search/history?includeSemantic=true');
  assert.deepEqual([...new Set(history.map(row => row.mode))].sort(), ['exact', 'fulltext', 'hybrid', 'semantic']);
  assert((await call(reader, 'get', '/search/history')).every(row => ['fulltext', 'exact'].includes(row.mode)));
  note('员工四方式搜索保存正确历史；未批准范围明确降级，主动查询携带统计键，后台仅轻量复验');

  for (const mode of ['fulltext', 'exact', 'semantic', 'hybrid']) {
    // Give each history row a unique synthetic query while retaining all four modes.
    await call(reader, 'post', '/search/history', { query: '历史回放-' + mode, mode, libraryId: b.id }, 204);
  }
  for (const mode of ['fulltext', 'exact', 'semantic', 'hybrid']) {
    await page.reload();
    await quickSearch();
    const pending = page.waitForResponse(r => {
      const url = new URL(r.url());
      return ['semantic', 'hybrid'].includes(mode)
        ? url.pathname === '/api/search/retrieval' && r.request().method() === 'POST' && r.request().postDataJSON().q === '历史回放-' + mode
        : url.pathname === '/api/search/fulltext' && url.searchParams.get('q') === '历史回放-' + mode;
    });
    await page.locator('.search-history-row').filter({ hasText: '历史回放-' + mode }).getByRole('button').first().click();
    const result = await pending;
    assert.equal(result.status(), 200);
    if (['semantic', 'hybrid'].includes(mode)) assert.equal(result.request().postDataJSON().method, mode);
    else assert.equal(new URL(result.url()).searchParams.get('mode') || 'fulltext', mode);
  }
  note('员工快捷历史四种方式逐条回放，查询范围和原方式保持一致');

  const beforeQuick = await counters(owner, b.id);
  const activeBeforeQuick = network.filter(item => ['/api/search/fulltext', '/api/search/retrieval'].includes(item.path)).length;
  const previewBeforeQuick = network.filter(item => item.path === '/api/search/quick').length;
  const quickField = await quickSearch();
  const quickResult = page.waitForResponse(r => new URL(r.url()).pathname === '/api/search/quick'
    && new URL(r.url()).searchParams.get('q') === '年度');
  await waitSuggestion('年度', () => quickField.fill('年度'));
  assert.equal((await quickResult).status(), 200);
  await page.locator('.quick-hit').filter({ hasText: docs.annual.title }).waitFor();
  const verifyQuick = await page.waitForResponse(r => new URL(r.url()).pathname === '/api/search/retrieval/verify', { timeout: 12000 });
  assert.equal(verifyQuick.status(), 204);
  assert(network.filter(item => item.path === '/api/search/quick').length > previewBeforeQuick);
  assert.equal(network.filter(item => ['/api/search/fulltext', '/api/search/retrieval'].includes(item.path)).length, activeBeforeQuick);
  assert.deepEqual(await counters(owner, b.id), beforeQuick);
  await closeQuick();
  note('单库快捷建议、自动资料预览及轻量复验均不增加搜索/问答/模型台账；未走主动全文或向量接口');

  await page.setViewportSize({ width: 390, height: 844 });
  await searchPage('差旅', 'fulltext');
  await page.locator('.scope-root .scope-pill').click();
  await page.locator('.scope-popup').getByRole('button', { name: '全部可访问知识库', exact: true }).click();
  await page.keyboard.press('Escape');
  await button(page, '搜索').click();
  await page.locator('button.search-result').filter({ hasText: docs.travel.title }).first().waitFor();
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
  await screenshot('mobile-results');
  const mobileField = await quickSearch();
  await waitSuggestion('差旅', () => mobileField.fill('差旅'));
  await button(page, '建议搜索：' + docs.travel.title).waitFor();
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
  await screenshot('mobile-suggestions');
  await closeQuick();
  note('390px搜索页面及建议浮层无页面横向溢出；实体手机未测试');

  await call(owner, 'delete', '/libraries/' + b.id + '/members/' + reader.user.id);
  for (const query of ['年度', '']) {
    const result = await response(reader, 'get', suggestionUrl(query, [a.id, b.id]));
    assert.equal(result.status(), 404);
    const body = await result.text();
    assert(!body.includes(docs.annual.title) && !body.includes(docs.merger.title) && !body.includes('"total"'));
  }
  const result = await response(reader, 'post', '/search/retrieval', { q: '差旅', libraryIds: [a.id, b.id], method: 'hybrid', page: 1, pageSize: 20, sort: 'relevance', includeInactive: false, rerank: false });
  assert.equal(result.status(), 404);
  assert((await suggestions(reader, '差旅', [a.id])).some(item => item.query === docs.travel.title));
  note('多库范围任一库撤权整组拒绝，空建议请求也不绕过范围核验，可读A库仍能独立查询');

  await searchPage('差旅', 'fulltext');
  await selectScope(a.name);
  const freshSearch = page.waitForResponse(r => new URL(r.url()).pathname === '/api/search/fulltext'
    && new URL(r.url()).searchParams.get('libraryId') === String(a.id));
  await button(page, '搜索').click();
  assert.equal((await freshSearch).status(), 200);
  const nearField = await quickSearch();
  await waitSuggestion('差旅报肖', () => nearField.fill('差旅报肖'));
  await button(page, '建议搜索：' + docs.travel.title).waitFor();
  const currentTravel = await call(owner, 'get', '/documents/' + docs.travel.id);
  await call(owner, 'put', '/documents/' + docs.travel.id + '/access', {
    version: currentTravel.version, restricted: true, userIds: [owner.user.id],
  });
  await page.getByText('暂无标题匹配，按回车搜索正文', { exact: true }).waitFor({ timeout: 12000 });
  await expectNoSuggestions();
  await closeQuick();
  note('近似建议即使没有快捷正文命中也独立复核授权，真实资料撤权后自动移除标题');
}

async function main() {
  const owner = await login('round136_admin', bootstrap);
  assert.deepEqual(await call(owner, 'get', '/libraries'), [], 'Formal cases require a fresh empty fixture; restart H2, do not reuse case state');
  initialEmptyBaseline = true;
  const author = await account(owner, 'suggestion_editor'), reader = await account(owner, 'R_A');
  const libraries = [];
  for (const name of ['搜索建议A库', '搜索建议B库']) {
    const library = await call(owner, 'post', '/libraries', { name, description: '独立H2合成验收；禁止生产使用' });
    libraries.push({ id: library.id, name });
    await call(owner, 'put', '/libraries/' + library.id + '/members', { userId: author.user.id, role: 'EDITOR' });
  }
  const [a, b] = libraries;
  await call(owner, 'put', '/libraries/' + a.id + '/members', { userId: reader.user.id, role: 'READER', canDownload: false });
  const docs = {
    travel: await publish(owner, author, a.id, '差旅报销制度', 'D_TRAVEL：2026年1月1日至2027年12月31日，上海住宿上限500元每天，北京住宿上限600元每天。'),
    secret: await publish(owner, author, a.id, '并购密令', 'D_SECRET：同库ACL隐藏哨兵，不允许读者获知。'),
    merger: await publish(owner, author, b.id, '并购计划', 'D_MERGER：无权B库隐藏哨兵。'),
    annual: await publish(owner, author, b.id, '年度总结', 'D_B：年度工作总结，仅开发附加检查期间受控授予R_A读取。'),
  };
  await call(owner, 'put', '/documents/' + docs.secret.id + '/access', { version: docs.secret.version, restricted: true, userIds: [owner.user.id] });
  assert.deepEqual((await call(reader, 'get', '/libraries')).map(row => row.id), [a.id]);
  assert.equal((await response(reader, 'get', '/documents/' + docs.secret.id)).status(), 404);
  note('独立空库基线；R_A仅可读A库，D_TRAVEL已独立审核，另有同库ACL及跨库隐藏资料');

  const { preview } = await import(pathToFileURL(path.join(root, 'frontend/node_modules/vite/dist/node/index.js')));
  process.chdir(path.join(root, 'frontend'));
  process.env.KNOWLEDGE_API_TARGET = api;
  server = await preview({ root: path.join(root, 'frontend'), preview: { host: '127.0.0.1', port: 4197, strictPort: true } });
  browser = await chromium.launch({ channel: 'msedge' });
  browserVersion = browser.version();
  page = await browser.newPage({ viewport: { width: 1440, height: 960 } });
  page.setDefaultTimeout(20000);
  page.on('pageerror', error => browserErrors.push(clean(error)));
  page.on('request', req => {
    const url = new URL(req.url());
    if (url.pathname.startsWith('/api/search/')) network.push({ path: url.pathname, method: req.method() });
  });
  await page.route('**/*', route => {
    const url = new URL(route.request().url());
    return ['127.0.0.1', 'localhost'].includes(url.hostname) ? route.continue() : route.abort();
  });
  await page.goto(ui + '/workspace');
  await page.getByLabel('账号', { exact: true }).fill(reader.username);
  await page.getByLabel('密码', { exact: true }).fill(reader.password);
  await button(page, '登录').click();
  await page.getByRole('navigation', { name: '工作台页面' }).waitFor();
  await formalCase(reader, docs);
  if (caseNumber === '3') await developmentChecks(owner, author, reader, libraries, docs);
  assert.deepEqual(browserErrors, []);
}

main().catch(async error => {
  failure = clean(error);
  if (formal.status === 'running') formal.status = 'failed';
  console.log('FAIL ' + failure);
  await page?.screenshot({ path: path.join(run, 'search-assistance-' + caseNumber + '-failure.png'), animations: 'disabled' }).catch(() => {});
}).finally(async () => {
  await browser?.close();
  await Promise.all(contexts.map(context => context.dispose()));
  if (server) await new Promise(resolve => server.httpServer.close(resolve));
  const result = {
    round: 138, status: failure ? 'failed' : 'passed', case: formal,
    environment: { api, ui, database: 'isolated H2 MySQL mode', browser: 'Microsoft Edge', browserVersion, initialEmptyBaseline },
    fixture: { actor: 'R_A', documents: ['D_TRAVEL', 'D_SECRET', 'D_MERGER', 'D_B'], syntheticOnly: true, independentRestartRequired: true },
    checks, error: failure, browserErrors, network,
    limits: ['One formal case per fresh fixture invocation', 'No production data or external model requests', 'Offline vector fixture; no claim of real semantic quality', '390px viewport is not a physical phone'],
    recordedAt: new Date().toISOString(),
  };
  const evidence = path.join(root, 'docs/evidence/search-assistance-acceptance-' + caseNumber + '-summary.json');
  fs.writeFileSync(evidence, JSON.stringify(result, null, 2) + '\n');
  if (failure) process.exitCode = 1;
});
