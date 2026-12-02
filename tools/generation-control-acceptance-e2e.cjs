// Original TC-039 state/control acceptance. Real HTTP/SSE/Edge, isolated controlled HTTP model.
// This protocol fixture never proves external model quality and must not run against production.
// node tools/generation-control-acceptance-e2e.cjs <private .local run directory> <1|2|3>
const fs = require('node:fs'), path = require('node:path'), http = require('node:http');
const assert = require('node:assert/strict'), { randomUUID } = require('node:crypto'), { pathToFileURL } = require('node:url');
const root = path.resolve(__dirname, '..'), run = path.resolve(process.argv[2] || ''), selected = process.argv[3];
assert(run.startsWith(path.join(root, '.local') + path.sep), 'Supply an isolated .local fixture directory');
assert(['1', '2', '3'].includes(selected), 'Select one original case and restart the fixture between cases');
const modules = process.env.PLAYWRIGHT_MODULE || path.join(fs.readFileSync(path.join(root, '.local/p5-current-acceptance-path.txt'), 'utf8').trim(), 'node_modules/playwright');
const { chromium, request } = require(modules), api = 'http://127.0.0.1:18102', ui = 'http://127.0.0.1:4197';
const secrets = [fs.readFileSync(path.join(run, 'bootstrap.txt'), 'utf8').trim()], clients = [], checks = [], errors = [], providerCalls = [], held = [], browserStreams = [];
const formal = { id: 'TC-039-0' + selected, status: 'not_executed' }, answer = '合成生成结果：差旅报销需保存有效发票。';
let provider, server, browser, context, page, failure, browserVersion, diagnostics, initialEmptyBaseline = false, clockAdvancedSeconds = 0, mode = 'hold';
const clean = value => secrets.filter(Boolean).reduce((text, secret) => text.replaceAll(secret, '[redacted]'), String(value.stack || value)).slice(0, 3500);
const button = (scope, name) => scope.getByRole('button', { name, exact: typeof name === 'string' });
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const note = (name, extra = {}) => { checks.push({ name, status: 'passed', ...extra }); console.log('PASS ' + name); };
async function until(test, label, timeout = 15000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) { if (await test()) return; await delay(100); }
  throw new Error('Timed out: ' + label);
}
async function response(actor, method, endpoint, data) {
  return actor.http[method]('/api' + endpoint, { headers: actor.headers, ...(data === undefined ? {} : { data }), timeout: 100000 });
}
async function call(actor, method, endpoint, data, expected = 200) {
  const result = await response(actor, method, endpoint, data); assert.equal(result.status(), expected, method + ' ' + endpoint.split('?')[0]);
  const text = await result.text(); return result.ok() && text ? JSON.parse(text) : null;
}
async function login(username, password) {
  const actor = { http: await request.newContext({ baseURL: api }), username, password }; clients.push(actor.http);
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
function settle(entry, behavior = 'succeed') {
  if (entry.res.destroyed || entry.res.writableEnded) return;
  if (behavior === 'fail') { entry.res.writeHead(502, { 'Content-Type': 'application/json' }); entry.res.end('{"message":"controlled provider failure"}'); return; }
  const value = JSON.stringify({ answer, inputTokens: 9, outputTokens: 4, receipt: 'controlled-' + entry.payload.requestId });
  entry.res.writeHead(200, { 'Content-Type': 'application/json' }); entry.res.end(value); entry.replied = true;
}
async function startProvider() {
  provider = http.createServer(async (req, res) => {
    if (req.method !== 'POST' || req.url !== '/answer') { res.writeHead(404); res.end(); return; }
    let raw = ''; for await (const data of req) { raw += data; assert(raw.length < 65536); }
    const payload = JSON.parse(raw); assert(payload.requestId && payload.evidenceCount > 0);
    const entry = { payload, res, behavior: mode, replied: false, receivedAt: new Date().toISOString() }; providerCalls.push(entry);
    res.on('close', () => { entry.closed = true; });
    if (mode === 'hold') held.push(entry); else settle(entry, mode);
  });
  await new Promise((resolve, reject) => { provider.once('error', reject); provider.listen(18109, '127.0.0.1', resolve); });
}
async function setup() {
  const admin = await login('round140_admin', secrets[0]), baseline = await call(admin, 'get', '/admin/round140/baseline');
  assert.equal(baseline.schema, 87); for (const key of ['libraries', 'conversations', 'modelCalls']) assert.equal(baseline[key], 0, 'Fresh initial fixture required');
  initialEmptyBaseline = true;
  const author = await account(admin, 'generation_author'), reader = await account(admin, 'R_A'), peer = await account(admin, 'U_B');
  const library = await call(admin, 'post', '/libraries', { name: '生成控制合成验收库', description: 'Controlled protocol data only' }); assert.equal(library.id, 1);
  await call(admin, 'put', '/libraries/1/members', { userId: author.user.id, role: 'EDITOR' });
  for (const actor of [reader, peer]) await call(admin, 'put', '/libraries/1/members', { userId: actor.user.id, role: 'READER', canDownload: false });
  const uploaded = await author.http.post('/api/libraries/1/documents', { headers: author.headers,
    multipart: { file: { name: '差旅报销生成控制.md', mimeType: 'text/markdown', buffer: Buffer.from('# 差旅报销\n\n差旅报销需保存有效发票。') } } });
  assert.equal(uploaded.status(), 200); const source = await uploaded.json();
  await until(async () => (await call(author, 'get', '/documents/' + source.id)).parseState === 'READY', 'real parser readiness');
  let document = await call(author, 'get', '/documents/' + source.id);
  await call(author, 'post', '/documents/' + source.id + '/transition', { version: document.version, action: 'submit' });
  document = await call(admin, 'get', '/documents/' + source.id);
  await call(admin, 'post', '/documents/' + source.id + '/transition', { version: document.version, action: 'approve' });
  const conversation = await call(reader, 'post', '/conversations/scoped', { title: formal.id + ' 合成生成控制', libraryIds: [1] });
  await startProvider();
  const frontend = path.join(root, 'frontend'), { preview } = await import(pathToFileURL(path.join(frontend, 'node_modules/vite/dist/node/index.js')));
  process.chdir(frontend); process.env.KNOWLEDGE_API_TARGET = api;
  server = await preview({ root: frontend, preview: { host: '127.0.0.1', port: 4197, strictPort: true } });
  browser = await chromium.launch({ channel: 'msedge', headless: true }); browserVersion = browser.version();
  context = await browser.newContext({ viewport: { width: 1440, height: 960 }, storageState: await reader.http.storageState() });
  page = await context.newPage(); page.setDefaultTimeout(22000); page.on('pageerror', error => errors.push(clean(error)));
  // Read a separate tee of the real server SSE as it arrives. The product retains its original
  // Response and timing; cancelling its reader must not discard already received test evidence.
  // This avoids Chromium/CDP response.text() after the product has cancelled an error stream.
  await page.addInitScript(() => {
    const nativeFetch = window.fetch.bind(window), captures = Object.create(null);
    window.__generationSseCapture140 = captures;
    window.fetch = async (input, init) => {
      const url = new URL(typeof input === 'string' || input instanceof URL ? input : input.url, location.href);
      const response = await nativeFetch(input, init);
      if (/^\/api\/conversations\/\d+\/turns\/stream$/.test(url.pathname) &&
          response.headers.get('content-type')?.includes('text/event-stream') && typeof init?.body === 'string') {
        const requestId = JSON.parse(init.body).requestId;
        if (requestId) {
          const record = { requestId, status: response.status, text: '', complete: false, readError: null, chunks: 0 };
          captures[requestId] = record;
          const reader = response.clone().body.getReader(), decoder = new TextDecoder();
          record.finished = (async () => {
            try {
              while (true) {
                const chunk = await reader.read();
                if (chunk.done) { record.text += decoder.decode(); record.complete = true; break; }
                record.text += decoder.decode(chunk.value, { stream: true }); record.chunks++;
              }
            } catch (failure) {
              record.text += decoder.decode(); record.readError = failure?.name || 'StreamReadError';
            } finally { reader.releaseLock(); }
          })();
        }
      }
      return response;
    };
  });
  await page.route('**/*', route => ['localhost', '127.0.0.1'].includes(new URL(route.request().url()).hostname) ? route.continue() : route.abort());
  await page.goto(ui + '/workspace/chat/' + conversation.id);
  await page.getByRole('textbox', { name: '继续追问', exact: true }).waitFor();
  note('独立空H2 V87、真实上传解析及独立审核，使用仅回环可达的受控HTTP模型与实际生成/计量协议');
  return { admin, author, reader, peer, conversation, source: source.id };
}
const generations = (actor, id) => call(actor, 'get', '/conversations/' + id + '/generations');
async function sendUi(id, trigger) {
  const requested = page.waitForRequest(req => new URL(req.url()).pathname === '/api/conversations/' + id + '/turns/stream' && req.method() === 'POST');
  // The trigger itself may wait/fail before this waiter is awaited. Observe rejection immediately
  // so the main failure handler can still take a screenshot, clean up, and write the report.
  requested.catch(() => {});
  if (trigger) await trigger();
  else { await page.getByRole('textbox', { name: '继续追问', exact: true }).fill('差旅报销'); await button(page, '发送问题').click(); }
  const payload = (await requested).postDataJSON();
  const completed = page.evaluate(async requestId => {
    const deadline = Date.now() + 100000;
    while (!window.__generationSseCapture140[requestId]) {
      if (Date.now() >= deadline) throw new Error('Real server SSE capture was not started');
      await new Promise(resolve => setTimeout(resolve, 25));
    }
    const record = window.__generationSseCapture140[requestId]; await record.finished;
    return { requestId: record.requestId, status: record.status, text: record.text,
      complete: record.complete, readError: record.readError, chunks: record.chunks };
  }, payload.requestId).then(record => { browserStreams.push(record); return record; });
  // An earlier UI assertion may fail while the independent clone is still pending.
  completed.catch(() => {});
  return { payload, completed };
}
async function screenshot(name) { await page.screenshot({ path: path.join(run, 'generation-control-' + selected + '-' + name + '.png'), animations: 'disabled' }); }
async function waitTerminal(reader, id, key, state) {
  await until(async () => (await generations(reader, id)).some(row => row.requestKey === key && row.state === state), 'terminal attempt ' + state);
  const rows = await generations(reader, id); return rows.find(row => row.requestKey === key);
}
function sse(text) {
  return text.split(/\n\n/).filter(Boolean).map(block => {
    const kind = block.match(/^event: (.+)$/m)?.[1], data = block.match(/^data: (.+)$/m)?.[1];
    return { kind, data: data ? JSON.parse(data) : null };
  });
}
async function bearerControls(admin, reader) {
  const issued = [];
  for (const scopes of [['KNOWLEDGE_ASK'], ['KNOWLEDGE_ASK'], ['SEARCH']]) {
    const value = await call(reader, 'post', '/api-credentials', { name: '生成停止合成协议检查', scopes, libraryIds: [1], expiresAt: new Date(Date.now() + 3600000).toISOString() });
    secrets.push(value.secret); issued.push(value);
  }
  const bearer = await request.newContext({ baseURL: api }); clients.push(bearer);
  const auth = value => ({ Authorization: 'Bearer ' + value.secret });
  const base = '/api/open/v1/libraries/1/conversations';
  const created = await bearer.post(base, { headers: { ...auth(issued[0]), 'Idempotency-Key': randomUUID() }, data: { title: 'Bearer慢速停止合成检查' } });
  assert.equal(created.status(), 200); const conversation = (await created.json()).data;
  const route = base + '/' + conversation.id, key = randomUUID(), callsBefore = providerCalls.length;
  mode = 'hold';
  const asking = bearer.post(route + '/turns', { headers: { ...auth(issued[0]), 'Idempotency-Key': key }, data: { version: conversation.version, question: '差旅报销' }, timeout: 100000 });
  asking.catch(() => {});
  await until(async () => providerCalls.length === callsBefore + 1, 'real Bearer provider admission');
  const history = route + '/generations', cancel = history + '/' + key + '/cancel';
  const listed = await bearer.get(history, { headers: auth(issued[0]) }); assert.equal(listed.status(), 200); assert.equal(listed.headers()['cache-control'], 'no-store');
  const listedValue = await listed.json(); assert.equal(listedValue.apiVersion, 'v1');
  assert(listedValue.data.some(row => row.requestKey === key && row.state === 'GENERATING'));
  assert(!JSON.stringify(listedValue).includes('差旅报销'), 'Generation status does not echo question or source contents');
  for (const [credential, status] of [[issued[1], 404], [issued[2], 403]]) {
    assert.equal((await bearer.get(history, { headers: auth(credential) })).status(), status);
    assert.equal((await bearer.post(cancel, { headers: auth(credential) })).status(), status);
  }
  const wrongLibrary = '/api/open/v1/libraries/999/conversations/' + conversation.id + '/generations';
  assert.equal((await bearer.get(wrongLibrary, { headers: auth(issued[0]) })).status(), 404);
  assert.equal((await bearer.post(cancel, { headers: auth(issued[0]), data: {} })).status(), 400);
  assert.equal((await bearer.post(cancel + '?force=true', { headers: auth(issued[0]) })).status(), 400);
  const stopped = await bearer.post(cancel, { headers: auth(issued[0]) }); assert.equal(stopped.status(), 200); assert.equal(stopped.headers()['cache-control'], 'no-store');
  await until(async () => {
    const result = await bearer.get(history, { headers: auth(issued[0]) });
    return (await result.json()).data.some(row => row.requestKey === key && row.state === 'CANCELLED');
  }, 'Bearer terminal cancellation');
  assert.equal((await asking).status(), 409);
  const terminal = (await (await bearer.post(cancel, { headers: auth(issued[0]) })).json()).data;
  const repeated = (await (await bearer.post(cancel, { headers: auth(issued[0]) })).json()).data;
  assert.equal(repeated.state, 'CANCELLED'); assert.equal(repeated.finishedAt, terminal.finishedAt);
  const detail = await bearer.get(route, { headers: auth(issued[0]) }); assert.equal((await detail.json()).data.turns.length, 0);
  await call(admin, 'delete', '/libraries/1/members/' + reader.user.id);
  assert.equal((await bearer.get(history, { headers: auth(issued[0]) })).status(), 404);
  assert.equal((await bearer.post(cancel, { headers: auth(issued[0]) })).status(), 404);
  await call(admin, 'put', '/libraries/1/members', { userId: reader.user.id, role: 'READER', canDownload: false });
  await call(reader, 'post', '/api-credentials/' + issued[0].credential.id + '/revoke', { version: issued[0].credential.version });
  assert.equal((await bearer.get(history, { headers: auth(issued[0]) })).status(), 401);
  assert.equal((await bearer.post(cancel, { headers: auth(issued[0]) })).status(), 401);
  const rotated = await call(reader, 'post', '/api-credentials/' + issued[1].credential.id + '/rotate', { version: issued[1].credential.version,
    name: '旋转后的合成凭据', scopes: ['KNOWLEDGE_ASK'], libraryIds: [1], expiresAt: new Date(Date.now() + 3600000).toISOString() }); secrets.push(rotated.secret);
  assert.equal((await bearer.get(history, { headers: auth(issued[1]) })).status(), 401);
  assert.equal(providerCalls.length, callsBefore + 1, 'Rejected credentials cannot trigger extra model requests');
  note('开发补测：真实Bearer慢请求可停止且重复停止幂等；同账号异凭据404、缺scope403、错库/成员撤权404、撤销及旧旋转凭据401，状态接口no-store且不泄露问题；不额外计正式用例');
}
async function main() {
  const { admin, reader, peer, conversation, source } = await setup(), id = conversation.id;
  formal.status = 'running';
  if (selected === '1') {
    const first = await sendUi(id);
    await until(async () => providerCalls.length === 1, 'slow provider request received');
    const record = (await generations(reader, id)).find(row => row.requestKey === first.payload.requestId); assert(record && record.state === 'GENERATING');
    assert.equal(new Date(record.deadlineAt) - new Date(record.startedAt), 60000, 'Actual production attempt deadline remains 60 seconds');
    await button(page, '停止生成').waitFor(); await screenshot('waiting');
    await button(page, '停止生成').click();
    const repeatedStop = await call(reader, 'post', '/conversations/' + id + '/generations/' + first.payload.requestId + '/cancel');
    assert(['CANCEL_REQUESTED', 'CANCELLED'].includes(repeatedStop.state));
    const cancelled = await waitTerminal(reader, id, first.payload.requestId, 'CANCELLED');
    const stoppedStream = await first.completed; assert.equal(stoppedStream.status, 200);
    // Include even an incomplete final event header in the stop fence assertion.
    assert(!/(?:^|\n)event: (?:answer|done)(?:\r?\n|$)/.test(stoppedStream.text));
    const stoppedEvents = sse(stoppedStream.complete ? stoppedStream.text : stoppedStream.text.slice(0, stoppedStream.text.lastIndexOf('\n\n') + 2));
    assert(!stoppedEvents.some(event => ['answer', 'done'].includes(event.kind)));
    assert.equal((await call(reader, 'get', '/conversations/' + id)).turns.length, 0);
    const again = await call(reader, 'post', '/conversations/' + id + '/generations/' + first.payload.requestId + '/cancel');
    assert.equal(again.state, 'CANCELLED'); assert.equal(again.finishedAt, cancelled.finishedAt);
    mode = 'succeed';
    const next = await sendUi(id, async () => { await button(page, '重试提交').waitFor(); await button(page, '重试提交').click(); });
    assert.notEqual(next.payload.requestId, first.payload.requestId);
    const nextStream = await next.completed; assert.equal(nextStream.status, 200); assert(nextStream.complete && !nextStream.readError);
    const events = sse(nextStream.text); assert(events.some(event => event.kind === 'done'));
    await page.locator('.answer-body').filter({ hasText: answer }).waitFor();
    assert.equal(await page.getByText('已提交停止请求，正在等待服务端确认。', { exact: true }).count(), 0,
      'A successful new attempt must not retain the earlier pending-stop message');
    assert.equal(await page.getByText('服务端已停止本次生成。', { exact: true }).count(), 0,
      'A successful new attempt must not retain the earlier stopped status');
    held.forEach(entry => settle(entry)); await delay(400);
    const detail = await call(reader, 'get', '/conversations/' + id); assert.equal(detail.turns.length, 1); assert.equal(detail.turns[0].answer, answer);
    assert(detail.turns[0].evidence.some(item => item.documentId === source));
    assert.equal(providerCalls.length, 2); await screenshot('stopped-and-retried');
    await page.setViewportSize({ width: 390, height: 844 }); assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1)); await screenshot('mobile');
    formal.actual = '真实网页停止受控慢速HTTP生成，原SSE没有answer/done且无回答保存；重复停止保持终态，新尝试UUID独立且成功保存一条带授权引用的回答，旧请求延迟返回不追加内容。';
    note('停止围栏、重复停止、独立重新生成、成功后清除旧停止提示及延迟旧结果保护通过');
  } else if (selected === '2') {
    const first = await sendUi(id);
    await until(async () => providerCalls.length === 1, 'slow provider request received');
    const row = (await generations(reader, id)).find(row => row.requestKey === first.payload.requestId);
    assert.equal(new Date(row.deadlineAt) - new Date(row.startedAt), 60000);
    const advanced = await call(admin, 'post', '/admin/round140/advance', { seconds: 61 }); clockAdvancedSeconds = advanced.advancedSeconds;
    await waitTerminal(reader, id, first.payload.requestId, 'TIMED_OUT');
    const timeoutStream = await first.completed; assert.equal(timeoutStream.status, 200); assert(timeoutStream.complete && !timeoutStream.readError);
    const events = sse(timeoutStream.text);
    assert(events.some(event => event.kind === 'error' && event.data.status === 504));
    assert(!events.some(event => ['answer', 'done'].includes(event.kind)));
    assert.equal((await call(reader, 'get', '/conversations/' + id)).turns.length, 0);
    await until(async () => await page.getByText(/生成已超时/).count() > 0, 'timeout message shown'); await screenshot('timeout');
    note('以隔离应用时钟越过真实60秒期限，超时状态和504事件保存，不产生完整回答；未修改操作系统时钟');
    const partial = '临时接收但必须隐藏的合成片段';
    await page.route('**/api/conversations/' + id + '/turns/stream', route => route.fulfill({ status: 200, contentType: 'text/event-stream', body:
      'event: progress\ndata: {"phase":"GENERATING"}\n\n' + 'event: answer\ndata: ' + JSON.stringify({ text: partial, turnId: 987654 }) + '\n\n' +
      'event: error\ndata: {"status":502,"message":"受控传输中断：回答未完成"}\n\n' }), { times: 1 });
    await button(page, '重试提交').click();
    await page.getByText(/受控传输中断：回答未完成/).waitFor();
    assert.equal(await page.getByText(partial, { exact: true }).count(), 0);
    assert.equal((await call(reader, 'get', '/conversations/' + id)).turns.length, 0);
    note('单独的SSE传输夹具验证收到answer后error不展示临时片段、不写完整答案；此检查不冒充真实提供方部分输出');
    // The transport fixture supplied a turnId with no corresponding saved server turn. The
    // product correctly requires reconciliation and does not offer automatic resubmission of
    // that uncertain attempt. Test a genuine provider 502 in a separate real empty conversation.
    const failureConversation = await call(reader, 'post', '/conversations/scoped', {
      title: formal.id + ' 独立提供方失败检查', libraryIds: [1],
    });
    await page.goto(ui + '/workspace/chat/' + failureConversation.id);
    await page.getByRole('textbox', { name: '继续追问', exact: true }).waitFor();
    mode = 'fail';
    const failed = await sendUi(failureConversation.id);
    const failedStream = await failed.completed; assert.equal(failedStream.status, 200); assert(failedStream.complete && !failedStream.readError);
    const failureEvents = sse(failedStream.text);
    assert(failureEvents.some(event => event.kind === 'error' && event.data.status === 502));
    await waitTerminal(reader, failureConversation.id, failed.payload.requestId, 'FAILED');
    assert.equal((await call(reader, 'get', '/conversations/' + id)).turns.length, 0);
    assert.equal((await call(reader, 'get', '/conversations/' + failureConversation.id)).turns.length, 0);
    assert.equal(providerCalls.length, 2); await screenshot('provider-failure');
    formal.actual = '真实受控HTTP慢请求越过60秒截止后TIMED_OUT/504，无完整答案；独立SSE部分片段后error被隐藏；在本条空基线内另建会话以真实UI发送，受控HTTP502产生FAILED且两会话均不保存回答，未知用量不伪造为0。';
  } else {
    const key = randomUUID(), body = { version: conversation.version, requestId: key, question: '差旅报销' };
    const first = reader.http.post('/api/conversations/' + id + '/turns/stream', { headers: { ...reader.headers, Accept: 'text/event-stream' }, data: body, timeout: 100000 });
    first.catch(() => {});
    await until(async () => providerCalls.length === 1, 'admitted provider invocation');
    assert.equal((await response(reader, 'post', '/conversations/' + id + '/turns', body)).status(), 429);
    assert.equal((await response(reader, 'post', '/conversations/' + id + '/turns', { ...body, requestId: randomUUID() })).status(), 429);
    assert.equal(providerCalls.length, 1);
    for (const actor of [peer, admin]) {
      assert.equal((await response(actor, 'get', '/conversations/' + id + '/generations')).status(), 404);
      assert.equal((await response(actor, 'post', '/conversations/' + id + '/generations/' + key + '/cancel')).status(), 404);
    }
    settle(held[0]); const completed = await first; assert.equal(completed.status(), 200);
    const events = sse(await completed.text()); assert(events.some(event => event.kind === 'done'));
    const replayed = await call(reader, 'post', '/conversations/' + id + '/turns', body); assert.equal(replayed.turns.length, 1);
    const repeated = await reader.http.post('/api/conversations/' + id + '/turns/stream', { headers: { ...reader.headers, Accept: 'text/event-stream' }, data: body });
    assert.equal(repeated.status(), 200); assert(sse(await repeated.text()).some(event => event.kind === 'done'));
    assert.equal((await response(reader, 'post', '/conversations/' + id + '/turns', { ...body, question: '不同内容不得复用请求键' })).status(), 409);
    const late = await call(reader, 'post', '/conversations/' + id + '/generations/' + key + '/cancel'); assert.equal(late.state, 'SUCCEEDED');
    assert.equal((await generations(reader, id)).length, 1); assert.equal(providerCalls.length, 1);
    await page.reload(); await page.locator('.answer-body').filter({ hasText: answer }).waitFor(); await screenshot('idempotent');
    formal.actual = '并发同键及同会话另键在真实慢请求期间429且仅一次提供方调用；成功后普通/流式同键重放均返回同一轮回答，不同内容复键409；迟到停止保持SUCCEEDED，他人及管理员无权查看或停止。';
    note('并发准入、成功重放、异内容复键、迟到停止及owner隔离通过');
    await bearerControls(admin, reader);
  }
  diagnostics = await call(admin, 'get', '/admin/round140/diagnostics');
  assert.equal(diagnostics.calls.length, providerCalls.length, 'Every actually admitted provider request has exactly one call ledger');
  assert(diagnostics.calls.every(row => row.engine_id === 'controlled-http-generation-r140' && row.simulated === false));
  for (const row of diagnostics.calls) {
    const actual = providerCalls.find(entry => entry.payload.requestId === row.request_id); assert(actual, 'Ledger request must match a real controlled HTTP request');
    if (row.state === 'SUCCEEDED') {
      assert(actual.replied); assert.equal(row.input_tokens, 9); assert.equal(row.output_tokens, 4); assert.equal(row.provider_request_id, 'controlled-' + row.request_id);
    } else {
      assert.equal(row.state, 'FAILED'); assert.equal(row.input_tokens, null); assert.equal(row.output_tokens, null); assert.equal(row.provider_request_id, null);
    }
  }
  assert.deepEqual(errors, []); formal.status = 'passed'; note(formal.id + ' 原始验收场景通过，实际调用与回执逐条一致');
}
main().catch(async error => {
  failure = clean(error); if (formal.status === 'running') formal.status = 'failed'; console.log('FAIL ' + failure);
  await page?.screenshot({ path: path.join(run, 'generation-control-' + selected + '-failure.png'), animations: 'disabled' }).catch(() => {});
}).finally(async () => {
  held.forEach(entry => { if (!entry.res.destroyed) entry.res.destroy(); });
  await context?.close(); await browser?.close(); await Promise.allSettled(clients.map(client => client.dispose()));
  if (server) await new Promise(resolve => server.httpServer.close(resolve));
  if (provider) { provider.closeAllConnections(); await new Promise(resolve => provider.close(resolve)); }
  fs.mkdirSync(path.join(root, 'docs/evidence'), { recursive: true });
  fs.writeFileSync(path.join(root, 'docs/evidence/generation-control-acceptance-' + selected + '-summary.json'), JSON.stringify({
    round: 140, status: failure ? 'failed' : 'passed', case: formal, recordedAt: new Date().toISOString(), checks, error: failure, browserErrors: errors,
    environment: { api, ui, database: 'isolated H2 MySQL mode', schema: 87, browser: 'Microsoft Edge', browserVersion, initialEmptyBaseline },
    fixture: { syntheticOnly: true, controlledModel: 'controlled-http-generation-r140', provider: '127.0.0.1:18109',
      productionAttemptDeadlineSeconds: 60, applicationClockAdvancedSeconds: clockAdvancedSeconds, systemClockChanged: false,
      queryRewriteEnabled: false, externalModelCalls: 0, realExternalModelQualityClaimed: false },
    providerCalls: providerCalls.map(entry => ({ requestId: entry.payload.requestId, question: entry.payload.question, behavior: entry.behavior,
      receivedAt: entry.receivedAt, replied: entry.replied, closed: !!entry.closed })), browserStreams, diagnostics,
    limits: ['Controlled loopback HTTP provider checks generation protocol and metering, not LLM quality',
      'One original case per fresh isolated baseline', 'The partial-answer/error browser check is an explicit transport fixture',
      'Application clock acceleration preserves the real 60-second deadline but does not test 60 seconds of wall-clock waiting', '390px viewport is not a physical phone'],
  }, null, 2) + '\n');
  if (failure) process.exitCode = 1;
});
