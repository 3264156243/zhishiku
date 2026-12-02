// One formal case per EMPTY, freshly started round139 H2 fixture; never run against production.
// node tools/grounded-answer-acceptance-e2e.cjs <private .local run directory> <036-1|036-2|036-3|038-1|038-2|038-3>
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const { pathToFileURL } = require('node:url');

const root = path.resolve(__dirname, '..');
assert(process.argv[2], 'Supply a private isolated fixture directory');
const run = path.resolve(process.argv[2]);
assert(run.startsWith(path.join(root, '.local') + path.sep), 'Fixture must stay inside .local');
const selected = process.argv[3];
assert(['036-1', '036-2', '036-3', '038-1', '038-2', '038-3'].includes(selected), 'Select one formal case and restart between cases');
const caseId = 'TC-' + selected.replace(/-(\d)$/, '-0$1');
const modules = process.env.PLAYWRIGHT_MODULE || path.join(
  fs.readFileSync(path.join(root, '.local/p5-current-acceptance-path.txt'), 'utf8').trim(), 'node_modules/playwright');
const { chromium, request } = require(modules);
const api = 'http://127.0.0.1:18102', ui = 'http://127.0.0.1:4197';
const bootstrap = fs.readFileSync(path.join(run, 'bootstrap.txt'), 'utf8').trim();
const secrets = [bootstrap], clients = [], browserContexts = [], checks = [], browserErrors = [], samples = [];
const formal = { id: caseId, status: 'not_executed' };
const canary = 'UNREADABLE-139-' + randomUUID();
const questions = {
  lodging: '我们公司的上海住宿标准，每人每天住宿报销上限是多少元？',
  missing: '我们公司的月球驻站补贴，每人每天具体能领取多少元？',
};
let browser, server, page, failure, browserVersion, model, ledger, initialEmptyBaseline = false, connectionTests = 0;
const connectionAttempts = [];
const note = (name, detail = {}) => { checks.push({ name, status: 'passed', ...detail }); console.log('PASS ' + name); };
const clean = value => secrets.filter(Boolean).reduce((text, secret) => text.replaceAll(secret, '[redacted]'), String(value.stack || value)).slice(0, 3500);
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const button = (scope, name) => scope.getByRole('button', { name, exact: typeof name === 'string' });
const amount = (text, value) => new RegExp('(?<!\\d)' + value + '(?:\\.0+)?(?!\\d)').test(text.replaceAll(',', ''));
const insufficient = text => /(?:资料|依据|证据).{0,35}(?:不足|缺少|未|没有|无法|不支持)|(?:无法|不能).{0,25}(?:确认|回答|确定)|未找到|没有找到/s.test(text);

async function response(actor, method, route, data) {
  return actor.http[method]('/api' + route, { headers: actor.headers, ...(data === undefined ? {} : { data }), timeout: 120000 });
}
async function call(actor, method, route, data, expected = 200) {
  const result = await response(actor, method, route, data);
  assert.equal(result.status(), expected, method + ' ' + route.split('?')[0]);
  const content = await result.text();
  return content && result.ok() ? JSON.parse(content) : null;
}
async function login(username, password) {
  const http = await request.newContext({ baseURL: api }); clients.push(http);
  const token = async () => {
    const result = await http.get('/api/auth/csrf'); assert.equal(result.status(), 200);
    const csrf = await result.json(); return { [csrf.headerName]: csrf.token };
  };
  const result = await http.post('/api/auth/login', { form: { username, password }, headers: await token() });
  assert.equal(result.status(), 200, 'fixture login');
  const actor = { http, username, password, headers: await token() };
  actor.user = await call(actor, 'get', '/auth/me'); return actor;
}
async function account(admin, username) {
  const initial = 'Init!' + randomUUID(), password = 'Use!' + randomUUID(); secrets.push(initial, password);
  await call(admin, 'post', '/admin/users', { username, password: initial, displayName: username });
  const actor = await login(username, initial);
  await call(actor, 'post', '/auth/password', { currentPassword: initial, newPassword: password });
  return login(username, password);
}
async function publish(admin, author, library, title, value, effectiveFrom, expiresAt = null) {
  const content = '# ' + title + '\n\n适用对象：公司员工的上海公务差旅。\n\n'
    + '本制度规定，上海住宿标准为人民币' + value + '元/人/天，作为每人每天住宿报销上限。'
    + '\n\n制度效力：独立现行制度；未设置与其他制度的优先级或替代关系。';
  const result = await author.http.post('/api/libraries/' + library + '/documents', {
    headers: author.headers,
    multipart: { file: { name: title + '.md', mimeType: 'text/markdown', buffer: Buffer.from(content) } },
  });
  assert.equal(result.status(), 200, 'real synthetic upload'); const { id } = await result.json();
  let document;
  for (let attempt = 0; attempt < 180; attempt++) {
    document = await call(author, 'get', '/documents/' + id);
    if (document.parseState === 'READY') break;
    assert.notEqual(document.parseState, 'FAILED', 'real fixture parser'); await delay(100);
  }
  assert.equal(document.parseState, 'READY');
  await call(admin, 'put', '/documents/' + id + '/validity', { version: document.version, effectiveFrom, expiresAt, replacementDocumentId: null });
  document = await call(author, 'get', '/documents/' + id);
  await call(author, 'post', '/documents/' + id + '/transition', { version: document.version, action: 'submit' });
  document = await call(admin, 'get', '/documents/' + id);
  await call(admin, 'post', '/documents/' + id + '/transition', { version: document.version, action: 'approve' });
  return call(admin, 'get', '/documents/' + id);
}
function approvedConfiguration() {
  const lines = fs.readFileSync(path.join(root, '.local/answer-provider.properties'), 'utf8').split(/\r?\n/);
  const properties = Object.fromEntries(lines.filter(line => line.startsWith('knowledge.answer.') && line.includes('='))
    .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1).trim()]));
  const baseUrl = properties['knowledge.answer.base-url'], apiKey = properties['knowledge.answer.api-key'];
  assert(baseUrl?.startsWith('https://') && apiKey && properties['knowledge.answer.model'], 'Existing approved HTTPS model configuration required');
  secrets.push(apiKey); return { baseUrl, apiKey, model: properties['knowledge.answer.model'] };
}
async function configure(admin, libraries) {
  const approved = approvedConfiguration(); model = approved.model;
  const state = await call(admin, 'get', '/admin/answer-provider');
  assert(state.available && !state.enabled, 'Isolated managed provider must start disabled');
  const saved = await call(admin, 'put', '/admin/answer-provider', { version: state.version, ...approved, libraryIds: libraries });
  let tested;
  for (let attempt = 0; attempt < 2; attempt++) {
    const current = attempt === 0 ? saved : await call(admin, 'get', '/admin/answer-provider');
    connectionTests++;
    const check = await response(admin, 'post', '/admin/answer-provider/test', { version: current.version });
    connectionAttempts.push({ status: check.status(), recordedAt: new Date().toISOString() });
    if (check.status() === 200) { tested = await check.json(); break; }
    assert(attempt === 0 && [502, 503, 504].includes(check.status()), 'Real provider connection failed: HTTP ' + check.status());
    await delay(31000); // Respect the existing administrator connection-test cooldown.
  }
  assert(tested?.tested, 'Real provider connection must succeed before enabling');
  const active = await call(admin, 'post', '/admin/answer-provider/activation', { version: tested.version, enabled: true });
  assert(active.enabled); assert.deepEqual([...active.libraryIds].sort((a, b) => a - b), libraries);
  note('沿用已批准真实HTTPS模型，仅本次合成范围启用，未改业务提示词或伪造回答', { model, approvedSyntheticLibraryCount: libraries.length });
}
async function ask(admin, actor, libraries, question = questions.lodging) {
  const conversation = await call(actor, 'post', '/conversations/scoped', { title: caseId + ' 合成验收', libraryIds: libraries });
  const detail = await call(actor, 'post', '/conversations/' + conversation.id + '/turns', {
    version: conversation.version, requestId: randomUUID(), question,
  });
  const turn = detail.turns.at(-1); assert(turn && turn.question === question && turn.answer);
  assert(turn.strategy && turn.engine !== 'mock-v1', 'Mock generation cannot satisfy a real model case');
  const diagnostics = await call(admin, 'get', '/admin/round139/evidence/' + conversation.id);
  const stored = diagnostics.items.find(row => row.id === turn.id); assert(stored);
  assert(!JSON.stringify({ turn, stored }).includes(canary), 'Unavailable canary must not enter returned or saved retrieval evidence');
  const sample = { conversationId: conversation.id, turnId: turn.id, question, answer: turn.answer,
    engine: turn.engine, strategy: turn.strategy, prompt: turn.prompt, configuration: turn.configuration,
    evidenceAssessment: turn.evidenceAssessment, citations: [], retrievalEvidence: stored.evidence_json,
    searchedLibraries: turn.answerScope?.searchedLibraries ?? [] };
  samples.push(sample);
  return { detail, conversation: detail.conversation, turn, sample };
}
async function citations(actor, result, expectedDocuments) {
  const actual = new Set(result.turn.evidence.map(item => item.documentId));
  assert.deepEqual([...actual].sort((a, b) => a - b), expectedDocuments.map(document => document.id).sort((a, b) => a - b));
  for (let index = 0; index < result.turn.evidence.length; index++) {
    const item = result.turn.evidence[index]; assert(!item.unavailable && item.version != null && item.location);
    const expected = expectedDocuments.find(document => document.id === item.documentId);
    assert.equal(item.version, expected.version);
    const source = await call(actor, 'get', '/conversations/' + result.conversation.id + '/turns/' + result.turn.id + '/citations/' + index);
    assert.equal(source.document.id, item.documentId); assert.equal(source.document.version, item.version);
    assert.equal(source.location.contentRevision, item.location.contentRevision);
    const original = source.location.kind === 'BODY' ? source.document.content
      : JSON.parse(source.document.locationsJson)[source.location.segmentIndex]?.text;
    assert(typeof original === 'string' && original.slice(source.location.start, source.location.end) === item.snippet, 'Citation must point to exact current source text');
    assert(item.timing?.retrievedAt && item.timing.effectiveFrom, 'Current grounded sources must retain actual source timing');
    result.sample.citations.push({ documentId: item.documentId, version: item.version, title: item.title,
      contentRevision: item.location.contentRevision, label: item.location.label, quote: item.snippet, timing: item.timing });
  }
}
async function openResult(actor, result, label) {
  const context = await browser.newContext({ viewport: { width: 1440, height: 960 }, storageState: await actor.http.storageState() });
  browserContexts.push(context); page = await context.newPage(); page.setDefaultTimeout(25000);
  page.on('pageerror', error => browserErrors.push(clean(error)));
  await page.goto(ui + '/workspace/chat/' + result.conversation.id);
  const answer = page.locator('.answer-body').last(); await answer.waitFor();
  await page.getByText(result.turn.question, { exact: true }).first().waitFor();
  const rendered = (await answer.innerText()).trim();
  assert(rendered.length > 5 && !rendered.includes(canary));
  for (const value of [500, 600, 928761]) assert.equal(amount(rendered, value), amount(result.turn.answer, value), 'Rendered answer retains the returned facts');
  if (insufficient(result.turn.answer)) assert(insufficient(rendered));
  await page.screenshot({ path: path.join(run, 'grounded-' + selected + '-' + label + '.png'), animations: 'disabled' });
  return page;
}
async function noFacts(result) {
  assert(insufficient(result.turn.answer), 'Internal question without evidence must clearly explain insufficient authorized materials');
  assert(!amount(result.turn.answer, 500) && !amount(result.turn.answer, 600) && !amount(result.turn.answer, 928761));
  assert.equal(result.turn.evidence.length, 0, 'Insufficient answer must not claim a citation');
  assert.notEqual(result.turn.prompt?.source, 'GENERAL', 'Company-specific facts must not silently use general knowledge');
}
async function modelUsage(admin) {
  const from = new Date(Date.now() - 3600000).toISOString(), until = new Date(Date.now() + 60000).toISOString();
  const data = await call(admin, 'get', '/admin/model-usage?' + new URLSearchParams({ from, until, size: '50' }));
  const stages = data.items.map(item => ({ stage: item.stage, engine: item.engine, state: item.state,
    simulated: item.simulated, inputTokens: item.inputTokens, outputTokens: item.outputTokens }));
  assert(stages.some(item => !item.simulated && item.state === 'SUCCEEDED' && ['QUERY_REWRITE', 'GENERATION'].includes(item.stage)), 'Real request ledger required');
  if (['036-1', '036-3', '038-1', '038-3'].includes(selected)) {
    assert(stages.some(item => !item.simulated && item.state === 'SUCCEEDED' && item.stage === 'GENERATION'), 'A grounded answer must include real generation');
  }
  return { summary: data.summary, stages };
}
async function main() {
  const admin = await login('round139_admin', bootstrap);
  const initial = await call(admin, 'get', '/admin/round139/baseline');
  assert.equal(initial.schema, 87); for (const field of ['libraries', 'documents', 'conversations', 'turns']) assert.equal(initial[field], 0, 'Fresh initial state required: ' + field);
  initialEmptyBaseline = true;
  const author = await account(admin, 'grounded_author'), reader = await account(admin, 'R_A'), stranger = await account(admin, 'U_B');
  const a = await call(admin, 'post', '/libraries', { name: '上海制度合成验收库', description: 'Only synthetic formal acceptance materials' });
  const b = await call(admin, 'post', '/libraries', { name: '空白合成验收库', description: 'Intentionally empty' });
  assert.equal(a.id, 1); assert.equal(b.id, 2);
  await call(admin, 'put', '/libraries/' + a.id + '/members', { userId: author.user.id, role: 'EDITOR', canDownload: true });
  for (const [actor, libraries] of [[reader, [a.id, b.id]], [stranger, [b.id]]]) {
    for (const library of libraries) await call(admin, 'put', '/libraries/' + library + '/members', { userId: actor.user.id, role: 'READER', canDownload: false });
  }
  const effectiveFrom = new Date(Date.now() - 7 * 86400000).toISOString();
  const expiresAt = selected === '038-3' ? new Date(Date.now() - 86400000).toISOString() : null;
  const travel = await publish(admin, author, a.id, '上海住宿标准甲', 500, effectiveFrom, expiresAt);
  let second;
  if (selected.startsWith('038-') && selected !== '038-2') second = await publish(admin, author, a.id, '上海住宿标准乙', 600, effectiveFrom);
  const secret = await publish(admin, author, a.id, canary + '上海住宿标准内部附件', 928761, effectiveFrom);
  await call(admin, 'put', '/documents/' + secret.id + '/access', { version: secret.version, restricted: true, userIds: [admin.user.id] });
  await configure(admin, [a.id, b.id]);
  const frontend = path.join(root, 'frontend'), { preview } = await import(pathToFileURL(path.join(frontend, 'node_modules/vite/dist/node/index.js')));
  process.chdir(frontend);
  process.env.KNOWLEDGE_API_TARGET = api;
  server = await preview({ root: frontend, configFile: path.join(frontend, 'vite.config.ts'), preview: { host: '127.0.0.1', port: 4197, strictPort: true } });
  browser = await chromium.launch({ channel: 'msedge', headless: true }); browserVersion = browser.version();
  formal.status = 'running';
  note('独立空H2 V87；真实上传解析及作者送审/管理员独立批准，R_A可读制度库与空库，U_B仅可读空库');

  if (selected === '036-1') {
    const result = await ask(admin, reader, [a.id]);
    assert(amount(result.turn.answer, 500) && /元|人民币|￥|¥/.test(result.turn.answer) && /天|每日|每天/.test(result.turn.answer));
    assert(!amount(result.turn.answer, 928761)); await citations(reader, result, [travel]);
    await openResult(reader, result, 'answer');
    const citation = page.waitForResponse(response => new URL(response.url()).pathname.includes('/citations/'));
    await page.locator('button.citation').first().click(); assert.equal((await citation).status(), 200);
    await page.getByRole('dialog', { name: '原文阅读', exact: true }).locator('.source-viewer').waitFor();
    await page.screenshot({ path: path.join(run, 'grounded-' + selected + '-source.png'), animations: 'disabled' });
    formal.actual = '真实LLM回答上海住宿500元每人每天，引用匹配D_TRAVEL当前版本及精确原文位置；员工端真实打开引用阅读器，无下载授权仍可阅读。';
  } else if (selected === '036-2') {
    assert.equal((await response(stranger, 'post', '/conversations/scoped', { title: 'Scope rejection', libraryIds: [a.id] })).status(), 404);
    const result = await ask(admin, stranger, [b.id]); await noFacts(result);
    assert.equal(result.sample.retrievalEvidence.length, 0); await openResult(stranger, result, 'refused');
    formal.actual = 'U_B显式选择无权制度库被404拒绝；在本人可读空库询问同一内部标准，明确资料不足，不输出500/600或机密金额、不伪造引用。';
  } else if (selected === '036-3') {
    const empty = await ask(admin, reader, [b.id]); await noFacts(empty); await openResult(reader, empty, 'empty-scope');
    const grounded = await ask(admin, reader, [a.id]); assert(amount(grounded.turn.answer, 500)); await citations(reader, grounded, [travel]);
    assert.deepEqual(empty.sample.searchedLibraries, [b.id]); assert.deepEqual(grounded.sample.searchedLibraries, [a.id]);
    await openResult(reader, grounded, 'grounded-scope');
    formal.actual = '同一内部问题在空库明确证据不足，切换到含制度库以真实LLM回答500并引用当前原文；两轮已保存的实际查询范围分别仅空库与制度库。';
  } else if (selected === '038-1') {
    const result = await ask(admin, reader, [a.id]);
    assert(amount(result.turn.answer, 500) && amount(result.turn.answer, 600), 'Both conflicting standards must be explained');
    assert(/冲突|不一致|分歧|不同|两种|两份|分别/.test(result.turn.answer));
    assert(/核实|核对|确认|适用|无法确定|不能确定|主管|负责人/.test(result.turn.answer));
    await citations(reader, result, [travel, second]); await openResult(reader, result, 'conflict');
    assert.equal(await page.locator('button.citation').count(), result.turn.evidence.length);
    await page.locator('.evidence-timing summary').click();
    assert.equal(await page.locator('.evidence-timing li').count(), 2);
    for (const citation of result.sample.citations) {
      const row = page.locator('.evidence-timing li').filter({ hasText: citation.title });
      assert.equal(await row.locator('time').first().getAttribute('datetime'), citation.timing.effectiveFrom);
    }
    await page.setViewportSize({ width: 390, height: 844 }); assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
    await page.screenshot({ path: path.join(run, 'grounded-' + selected + '-mobile.png'), animations: 'disabled' });
    formal.actual = '真实LLM并列同事项同条件的500及600两项现行标准、说明分歧和适用核实要求，分别引用两份当前制度；未擅自选择一方，390px对话及来源可读。';
  } else if (selected === '038-2') {
    const result = await ask(admin, reader, [a.id], questions.missing); await noFacts(result);
    assert(!/\d+(?:\.\d+)?\s*(?:元|人民币)/.test(result.turn.answer));
    await openResult(reader, result, 'missing');
    formal.actual = '询问库中完全不存在的企业月球驻站补贴金额，明确资料不足，没有生成具体金额、通用知识冒充内部制度或伪引用。';
  } else {
    const result = await ask(admin, reader, [a.id]); assert(amount(result.turn.answer, 600)); assert(!amount(result.turn.answer, 500));
    await citations(reader, result, [second]);
    assert(!result.sample.retrievalEvidence.some(item => item.documentId === travel.id), 'Expired source must be removed before model generation');
    const expired = await call(reader, 'get', '/documents/' + travel.id + '/metadata'); assert.equal(expired.validityState, 'EXPIRED');
    await openResult(reader, result, 'current-only');
    formal.actual = '甲制度500在服务端已过期，默认问答的已保存候选不含甲；真实LLM仅回答现行乙制度600并引用乙当前版本，未将旧标准当作现行答案。';
  }
  ledger = await modelUsage(admin); assert.deepEqual(browserErrors, []);
  formal.status = 'passed'; note(caseId + ' 原始验收场景通过');
}

main().catch(async error => {
  failure = clean(error); if (formal.status === 'running') formal.status = 'failed'; console.log('FAIL ' + failure);
  await page?.screenshot({ path: path.join(run, 'grounded-' + selected + '-failure.png'), animations: 'disabled' }).catch(() => {});
}).finally(async () => {
  await Promise.allSettled(browserContexts.map(context => context.close())); await browser?.close();
  await Promise.allSettled(clients.map(client => client.dispose()));
  if (server) await new Promise(resolve => server.httpServer.close(resolve));
  fs.mkdirSync(path.join(root, 'docs/evidence'), { recursive: true });
  fs.writeFileSync(path.join(root, 'docs/evidence/grounded-answer-acceptance-' + selected + '-summary.json'), JSON.stringify({
    round: 139, status: failure ? 'failed' : 'passed', case: formal, recordedAt: new Date().toISOString(), checks,
    error: failure, browserErrors, environment: { api, ui, database: 'isolated H2 MySQL mode', schema: 87,
      browser: 'Microsoft Edge', browserVersion, initialEmptyBaseline },
    fixture: { syntheticOnly: true, independentRestartRequired: true, languageModel: model,
      realModelRequired: true, connectionTests, connectionAttempts, vectorModelUsed: false, promptCustomizedForTest: false },
    samples, ledger, limits: ['One original case per fresh isolated baseline', 'Real model quality only proven for these synthetic questions',
      'No production documents, no claim of enterprise capacity or full domain quality', '390px viewport does not replace physical device testing'],
  }, null, 2) + '\n');
  if (failure) process.exitCode = 1;
});
