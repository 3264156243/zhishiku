// node tools/note-writing-acceptance-e2e.cjs 047-01|047-02|047-03 [--with-references|--with-submission]
// Starts an isolated Java/H2 API, HTTP model protocol fixture and Edge on random loopback ports.
// Uses synthetic text only. The configured writing adapter makes real HTTP requests to the fixture.
const assert = require('node:assert/strict');
const { createHash, randomUUID } = require('node:crypto');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const fs = require('node:fs');
const { createServer } = require('node:http');
const path = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { pathToFileURL } = require('node:url');

const root = path.resolve(__dirname, '..');
const local = path.join(root, '.local');
const selected = process.argv[2];
assert(/^047-0[123]$/.test(selected || ''), 'Choose an original TC-047 case');
const withSubmission = process.argv[3] === '--with-submission';
assert(!withSubmission || selected === '047-01', 'Round 147 checks extend TC-047-01');
const withReferences = withSubmission || process.argv[3] === '--with-references';
const round = withSubmission ? 147 : withReferences ? 146 : 145;
const caseId = 'TC-' + selected;
const run = fs.mkdtempSync(path.join(local, 'round' + round + '-' + selected + '-'));
const playwright = process.env.PLAYWRIGHT_MODULE || path.join(
  fs.readFileSync(path.join(local, 'p5-current-acceptance-path.txt'), 'utf8').trim(),
  'node_modules/playwright',
);
const { chromium, request } = require(playwright);
const fixtureKey = 'local-writing-protocol-fixture';
const bootstrap = 'Qa!' + randomUUID();
const credentials = [bootstrap, fixtureKey];
const checks = [], browserErrors = [], screenshots = [], requests = [];
const modelPlans = [], modelCalls = [], fixtureErrors = [], httpContexts = [];
const noteTitle = '选区验收标题秘密边界';
const prefix = '第一段保留 😀 **原格式保留**\r\n\r\n## 第二段\r\n';
const selection = '第二段长句，需要进行精简。\r\n这也是选区。';
const suffix = '\r\n- [保留列表](https://example.invalid/fixture)';
const content = prefix + selection + suffix;
const proposed = '精简后的建议 **保留 Markdown** 😀';
const timeoutMs = 20_000;
let model, java, preview, browser, api, ui, baseline, failure, details;
let javaPort, javaLog = '', logStream, launchError, browserVersion, frontendEntrypointSha256, adminEntrypointSha256;

const digest = value => createHash('sha256').update(value).digest('hex');
const tidy = error => credentials.reduce((value, secret) =>
  value.split(secret).join('[redacted]'), String(error?.stack || error)).slice(0, 2600);
const button = (within, name) => within.getByRole('button', { name, exact: true });
const region = (within, name) => within.getByRole('region', { name, exact: true });
const notePath = id => '/notes/' + id;
const writing = (id, stage) => notePath(id) + '/writing/' + stage;
const normalized = text => text.replace(/\r\n?/g, '\n');
const record = name => { checks.push({ name, status: 'passed' }); console.log('PASS ' + name); };

function deferred() {
  let resolve;
  const promise = new Promise(accept => { resolve = accept; });
  return { promise, resolve };
}

function expectModel(operation, expectedText, {
  mode = 'success', result = proposed, targetLanguage, references = [],
} = {}) {
  const planned = { operation, expectedText, mode, result, targetLanguage, references,
    seen: deferred(), release: deferred() };
  modelPlans.push(planned);
  return planned;
}

async function waitSeen(planned) {
  const timeout = AbortSignal.timeout(8_000);
  const seen = await Promise.race([
    planned.seen.promise,
    once(timeout, 'abort').then(() => false),
  ]);
  assert(seen, 'Writing adapter did not reach the loopback model fixture');
}

async function modelRequest(incoming, outgoing) {
  let action;
  try {
    assert.equal(incoming.method, 'POST');
    assert.equal(incoming.url, '/v1/chat/completions');
    assert(incoming.headers.authorization === 'Bearer ' + fixtureKey, 'Expected fixture authorization');
    const chunks = [];
    let length = 0;
    for await (const block of incoming) {
      length += block.length;
      assert(length < 40_000, 'Fixture model envelope must be bounded');
      chunks.push(block);
    }
    const payload = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    action = modelPlans.shift();
    assert(action, 'Unscheduled writing model call');
    assert.equal(payload.model, 'fixture-writer');
    assert.equal(payload.messages.length, 2);
    assert.equal(payload.messages[0].role, 'system');
    assert.equal(payload.messages[1].role, 'user');
    const serialized = JSON.stringify(payload);
    for (const outsideSelection of [noteTitle, '第一段保留', '保留列表'])
      assert(!serialized.includes(outsideSelection), 'No text outside the saved range may be sent');
    assert.deepEqual(JSON.parse(payload.messages[1].content), {
      operation: action.operation, selection: action.expectedText,
      ...(action.targetLanguage ? { targetLanguage: action.targetLanguage } : {}),
      ...(action.references.length ? { references: action.references.map(excerpt => ({ excerpt })) } : {}),
    });
    modelCalls.push({
      operation: action.operation, selectionSha256: digest(action.expectedText), mode: action.mode,
      ...(action.references.length ? { referenceSha256: action.references.map(digest) } : {}),
    });
    action.seen.resolve(true);

    if (action.mode === 'hold' || action.mode === 'timeout') {
      await Promise.race([action.release.promise, once(outgoing, 'close')]);
      if (outgoing.destroyed) return;
    }
    outgoing.setHeader('Content-Type', 'application/json');
    if (action.mode === 'failure') {
      outgoing.writeHead(503);
      outgoing.end(JSON.stringify({ error: 'private-response-boundary-marker' }));
      return;
    }
    outgoing.end(JSON.stringify({
      id: 'writing-fixture-response', model: 'fixture-writer',
      choices: [{ finish_reason: 'stop', message: { content: action.result } }],
      usage: { prompt_tokens: 12, completion_tokens: 34 },
    }));
  } catch (error) {
    fixtureErrors.push(tidy(error));
    action?.seen.resolve(false);
    if (!outgoing.destroyed) {
      outgoing.writeHead(400);
      outgoing.end();
    }
  }
}

function javaClasspath() {
  const report = path.join(root, 'backend/target/surefire-reports/TEST-cn.zhixu.knowledge.ConversationTest.xml');
  const xml = fs.readFileSync(report, 'utf8');
  const value = xml.match(/<property name="java\.class\.path" value="([^"]+)"/u)?.[1];
  assert(value && value.includes('h2-') && value.includes('test-classes'), 'Run Maven test compilation before the fixture');
  return value.replace(/&(amp|quot|apos|lt|gt);/g, (_, entity) =>
    ({ amp: '&', quot: '"', apos: "'", lt: '<', gt: '>' })[entity]);
}

async function startApi() {
  model = createServer((incoming, outgoing) => { void modelRequest(incoming, outgoing); });
  model.listen(0, '127.0.0.1');
  await once(model, 'listening');
  const modelBase = 'http://127.0.0.1:' + model.address().port + '/v1';
  const standaloneEnv = {};
  for (const name of ['SystemRoot', 'SystemDrive', 'WINDIR', 'PATH', 'TEMP', 'TMP', 'USERPROFILE', 'HOME']) {
    if (process.env[name]) standaloneEnv[name] = process.env[name];
  }
  logStream = fs.createWriteStream(path.join(run, 'backend.log'), { flags: 'wx' });
  const javaExe = process.env.JAVA_HOME
    ? path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
    : 'java';
  java = spawn(javaExe, ['-cp', javaClasspath(), 'cn.zhixu.knowledge.KnowledgeApplication'], {
    cwd: run, stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true,
    env: {
      ...standaloneEnv,
      SPRING_CONFIG_IMPORT: 'optional:file:round145-empty.properties',
      SPRING_PROFILES_ACTIVE: 'test,round145-fixture',
      SERVER_ADDRESS: '127.0.0.1', SERVER_PORT: '0',
      SPRING_DATASOURCE_URL: 'jdbc:h2:mem:round145;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;TIME ZONE=UTC',
      SPRING_DATASOURCE_USERNAME: 'sa', SPRING_DATASOURCE_PASSWORD: '',
      SPRING_FLYWAY_USER: 'sa', SPRING_FLYWAY_PASSWORD: '',
      KNOWLEDGE_BOOTSTRAP_USERNAME: 'round145_admin', KNOWLEDGE_BOOTSTRAP_PASSWORD: bootstrap,
      KNOWLEDGE_TASKS_ENABLED: 'false', KNOWLEDGE_STORAGE_ROOT: path.join(run, 'objects'),
      KNOWLEDGE_ANSWER_PROVIDER: 'mock', KNOWLEDGE_ANSWER_MANAGEMENT_ENABLED: 'false',
      KNOWLEDGE_ANSWER_QUERY_REWRITE_ENABLED: 'false', KNOWLEDGE_EMBEDDING_API_KEY: '',
      KNOWLEDGE_WRITING_ENABLED: 'true', KNOWLEDGE_WRITING_APPROVED_USERNAMES: 'round145_owner',
      KNOWLEDGE_WRITING_BASE_URL: modelBase, KNOWLEDGE_WRITING_MODEL: 'fixture-writer',
      KNOWLEDGE_WRITING_API_KEY: fixtureKey,
      KNOWLEDGE_WRITING_MONTHLY_CALL_LIMIT: selected === '047-02' ? '2' : '100',
      KNOWLEDGE_WRITING_TIMEOUT_SECONDS: selected === '047-02' ? '2' : '15',
      ...(withReferences ? { KNOWLEDGE_WRITING_APPROVED_LIBRARY_IDS: '1' } : {}),
    },
  });
  java.on('error', error => { launchError = error; });
  function output(chunk) {
    logStream.write(chunk);
    javaLog = (javaLog + chunk.toString()).slice(-12000);
    const port = javaLog.match(/Tomcat started on port (\d+) \(/)?.[1];
    if (port) javaPort = Number(port);
  }
  java.stdout.on('data', output);
  java.stderr.on('data', output);
  const startup = Date.now() + 45_000;
  while (Date.now() < startup && java.exitCode === null) {
    if (launchError) throw launchError;
    if (javaPort) {
      const url = 'http://127.0.0.1:' + javaPort;
      const healthy = await fetch(url + '/actuator/health', { signal: AbortSignal.timeout(2_000) })
        .then(response => response.ok).catch(() => false);
      if (healthy) { api = url; return; }
    }
    await delay(300);
  }
  throw new Error('Disposable API failed to start; see private backend.log in ' + run);
}

async function call(actor, method, route, data, expected = 200) {
  const result = await hit(actor, method, route, data);
  assert.equal(result.status(), expected, method + ' ' + route);
  const response = result.ok() ? await result.text() : '';
  return response ? JSON.parse(response) : null;
}

function hit(actor, method, route, data) {
  return actor.http[method]('/api' + route, {
    headers: actor.csrf, ...(data === undefined ? {} : { data }), timeout: timeoutMs,
  });
}

async function login(username, password) {
  const http = await request.newContext({ baseURL: api });
  httpContexts.push(http);
  async function csrf() {
    const response = await http.get('/api/auth/csrf');
    assert.equal(response.status(), 200);
    const values = await response.json();
    return { [values.headerName]: values.token };
  }
  const login = await http.post('/api/auth/login', { form: { username, password }, headers: await csrf() });
  assert.equal(login.status(), 200);
  const actor = { http, csrf: await csrf(), username, password };
  actor.user = await call(actor, 'get', '/auth/me');
  return actor;
}

async function account(admin, username) {
  const initial = 'Init!' + randomUUID(), password = 'Use!' + randomUUID();
  credentials.push(initial, password);
  await call(admin, 'post', '/admin/users', { username, password: initial, displayName: username });
  const actor = await login(username, initial);
  assert.equal((await hit(actor, 'post', '/auth/password', {
    currentPassword: initial, newPassword: password,
  })).status(), 200);
  return login(username, password);
}

async function createNote(actor, text = content) {
  const result = await call(actor, 'post', '/notes', { title: noteTitle, content: text, version: 0 });
  return call(actor, 'get', notePath(result.id));
}

function selectionRequest(note, selectedText, operation) {
  const startUtf16 = note.content.indexOf(selectedText);
  assert(startUtf16 >= 0, 'Fixture selected text must exist in saved note');
  return { version: note.version, startUtf16, endUtf16: startUtf16 + selectedText.length, operation };
}

async function startBrowser() {
  const frontend = path.join(root, 'frontend');
  frontendEntrypointSha256 = digest(fs.readFileSync(path.join(frontend, 'dist/workspace.html')));
  if (withSubmission) adminEntrypointSha256 = digest(fs.readFileSync(path.join(frontend, 'dist/index.html')));
  const { preview: startPreview } = await import(
    pathToFileURL(path.join(frontend, 'node_modules/vite/dist/node/index.js')));
  process.chdir(frontend);
  process.env.KNOWLEDGE_API_TARGET = api;
  preview = await startPreview({ root: frontend, preview: { host: '127.0.0.1', port: 0, strictPort: true } });
  ui = 'http://127.0.0.1:' + preview.httpServer.address().port;
  browser = await chromium.launch({ channel: 'msedge', headless: true });
  browserVersion = browser.version();
}

async function openAs(actor, routePath, width) {
  const context = await browser.newContext({
    storageState: await actor.http.storageState(), viewport: { width, height: width === 390 ? 844 : 960 },
    serviceWorkers: 'block',
  });
  const page = await context.newPage();
  page.setDefaultTimeout(timeoutMs);
  page.on('pageerror', error => browserErrors.push(tidy(error)));
  await context.route('**/*', route => new URL(route.request().url()).origin === ui
    ? route.continue() : route.abort());
  await page.goto(ui + routePath);
  return page;
}

async function openEditor(actor, note, width) {
  const page = await openAs(actor, '/workspace/notes/' + note.id, width);
  await region(page, '笔记编辑器').waitFor();
  return page;
}

const body = page => page.getByRole('textbox', { name: '正文（Markdown）', exact: true });
const panel = page => page.getByRole('dialog', { name: 'AI 写作', exact: true });

async function openWriting(page, note, selectedText, operation) {
  const editor = body(page);
  assert.equal(await editor.inputValue(), normalized(note.content));
  await editor.focus();
  await editor.evaluate((node, text) => {
    const start = node.value.indexOf(text);
    if (start < 0) throw new Error('No normalized selection in editor');
    node.setSelectionRange(start, start + text.length);
    node.dispatchEvent(new Event('select', { bubbles: true }));
  }, normalized(selectedText));
  await button(page, 'AI 写作').click();
  const dialog = panel(page);
  await dialog.waitFor();
  const choice = dialog.getByRole('combobox', { name: /写作操作/ });
  try {
    await choice.selectOption(operation);
  } catch (error) {
    throw new Error('Writing controls unavailable: ' + await dialog.innerText(), { cause: error });
  }
  return dialog;
}

function browserResponse(page, id, stage) {
  const response = page.waitForResponse(row => row.request().method() === 'POST'
    && new URL(row.url()).pathname === '/api' + writing(id, stage));
  response.catch(() => {});
  return response.then(row => {
    requests.push({ label: stage, status: row.status(), requestId: row.headers()['x-request-id'] || null });
    return row;
  });
}

async function generate(page, dialog, note) {
  const result = browserResponse(page, note.id, 'generate');
  await button(dialog, '生成建议').click();
  return result;
}

async function screenshot(page, name, dialog = panel(page)) {
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1),
    'Viewport must not overflow: ' + name);
  if (dialog) {
    assert(await dialog.evaluate(node => node.scrollWidth <= node.clientWidth + 1),
      'Dialog must fit: ' + name);
  }
  const filename = caseId + '-' + name + '.png';
  await page.screenshot({ path: path.join(run, filename), animations: 'disabled' });
  screenshots.push(filename);
}

async function fingerprints(admin, note) {
  const result = await call(admin, 'get', '/admin/round145/note/' + note.id);
  assert.deepEqual(result.saved, {
    version: note.version, titleSha256: digest(note.title), contentSha256: digest(note.content),
  });
  assert(result.history.some(row => row.version === note.version
    && row.contentSha256 === result.saved.contentSha256));
  return result;
}

async function ledger(admin, note) {
  const rows = await call(admin, 'get', '/admin/round145/calls/' + note.id);
  return rows.map(row => Object.fromEntries(Object.entries(row).map(([name, value]) =>
    [name.toLowerCase(), value])));
}

function assertNoStore(response) {
  assert.match(response.headers()['cache-control'] || '', /\bno-store\b/i);
}

async function normal(admin, owner, peer) {
  const note = await createNote(owner);
  assert.equal(note.content, content, 'Fixture must exercise actual persisted CRLF');
  const range = selectionRequest(note, selection, 'SUMMARIZE');
  const availability = await hit(owner, 'get', writing(note.id, 'availability'));
  assert.equal(availability.status(), 200);
  assertNoStore(availability);
  assert.equal((await availability.json()).available, true);
  const ownPeerNote = await createNote(peer);
  assert.equal((await call(peer, 'get', writing(ownPeerNote.id, 'availability'))).available, false);
  assert.equal((await hit(peer, 'post', writing(ownPeerNote.id, 'generate'), {
    ...range, version: ownPeerNote.version, requestId: randomUUID(),
  })).status(), 403);
  assert.deepEqual(await ledger(admin, ownPeerNote), []);

  const preflight = await hit(owner, 'post', writing(note.id, 'preflight'), range);
  assert.equal(preflight.status(), 200);
  assertNoStore(preflight);
  const metadata = await preflight.json();
  assert.equal(metadata.characters, [...selection].length);
  assert.equal(metadata.startUtf16, range.startUtf16);
  assert.equal(metadata.endUtf16, range.endUtf16);
  assert(!(await preflight.text()).includes(selection));
  assert.deepEqual(await ledger(admin, note), []);

  const page = await openEditor(owner, note, 1440);
  const dialog = await openWriting(page, note, selection, 'SUMMARIZE');
  const before = await fingerprints(admin, note);
  const expected = expectModel('SUMMARIZE', selection);
  const generated = await generate(page, dialog, note);
  await waitSeen(expected);
  assert.equal(generated.status(), 200);
  assertNoStore(generated);
  const sent = generated.request().postDataJSON();
  assert.deepEqual(sent, { ...range, requestId: sent.requestId });
  assert.match(sent.requestId, /^[0-9a-f-]{36}$/i);
  const draft = await generated.json();
  assert.equal(draft.result, proposed);
  assert.equal(draft.version, note.version);
  assert.equal(draft.startUtf16, range.startUtf16);
  assert.equal(draft.endUtf16, range.endUtf16);
  assert(Date.parse(draft.expiresAt) > Date.now());
  await dialog.getByText(proposed, { exact: true }).waitFor();
  assert.deepEqual(await fingerprints(admin, note), before);
  await screenshot(page, 'normal-preview');
  record('员工实际操作选区生成，模型只收到保存版选区，预览阶段原笔记和历史保持');

  const repeated = await hit(owner, 'post', writing(note.id, 'generate'), sent);
  assert([200, 409].includes(repeated.status()), 'Same request key replays or reports prior use');
  assert.equal(modelCalls.length, 1, 'Retry must not resend text');
  const applyRequest = { candidateId: draft.candidateId };
  for (const actor of [admin, peer]) {
    for (const [method, stage, payload] of [
      ['get', 'availability'], ['post', 'generate', { ...range, requestId: randomUUID() }],
      ['post', 'apply', applyRequest],
    ]) {
      const denied = await hit(actor, method, writing(note.id, stage), payload);
      assert.equal(denied.status(), 404, 'Every writing path requires the note owner');
      const body = await denied.text();
      for (const privateText of [noteTitle, selection, proposed, draft.candidateId])
        assert(!body.includes(privateText));
    }
  }

  const awaitingApply = browserResponse(page, note.id, 'apply');
  await button(dialog, '确认替换').click();
  const applied = await awaitingApply;
  assert.equal(applied.status(), 200);
  assertNoStore(applied);
  assert.deepEqual(applied.request().postDataJSON(), applyRequest);
  const receipt = await applied.json();
  assert.equal(receipt.version, note.version + 1);
  await dialog.waitFor({ state: 'hidden' });
  const saved = await call(owner, 'get', notePath(note.id));
  assert.equal(saved.title, note.title);
  assert.equal(saved.content, prefix + proposed + suffix);
  assert.equal(saved.version, note.version + 1);
  assert.equal(await body(page).inputValue(), normalized(saved.content));
  const after = await fingerprints(admin, saved);
  assert.deepEqual(after.history, [...before.history, after.saved]);
  assert.deepEqual(await call(owner, 'post', writing(note.id, 'apply'), applyRequest), receipt);
  assert.deepEqual(await fingerprints(admin, saved), after);
  const rows = await ledger(admin, saved);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].operation, 'SUMMARIZE');
  assert.equal(rows[0].state, 'SUCCEEDED');
  assert.equal(rows[0].simulated, true);
  assert.equal(Number(rows[0].input_tokens), 12);
  assert.equal(Number(rows[0].output_tokens), 34);
  assert.equal(Number(rows[0].user_id), owner.user.id);
  assert.equal(rows[0].request_id, sent.requestId);
  assert.equal(modelCalls.length, 1);
  record('确认仅替换原UTF-16区间，保留CRLF、格式及标题，重复请求无重复调用或保存');
  return { saved: after, ledger: rows, peerDenied: true };
}

async function failures(admin, owner) {
  const note = await createNote(owner);
  const page = await openEditor(owner, note, 390);
  const dialog = await openWriting(page, note, selection, 'EXPAND');
  const before = await fingerprints(admin, note);
  const expectedFailure = expectModel('EXPAND', selection, { mode: 'failure' });
  const failed = await generate(page, dialog, note);
  await waitSeen(expectedFailure);
  assert.equal(failed.status(), 502, 'Upstream failure should have a safe HTTP status');
  assert(!(await failed.text()).includes('private-response-boundary-marker'));
  const alert = dialog.getByRole('alert');
  await alert.waitFor();
  assert(!(await alert.innerText()).includes('private-response-boundary-marker'));
  assert.equal(await body(page).inputValue(), normalized(note.content));
  assert.equal(await button(dialog, '确认替换').count(), 0);
  assert.deepEqual(await fingerprints(admin, note), before);
  await screenshot(page, 'provider-failure');
  record('模型故障显示失败，原选区和历史未写入，服务端错误细节未显示');

  const failedPayload = failed.request().postDataJSON();
  assert.equal((await hit(owner, 'post', writing(note.id, 'generate'), failedPayload)).status(), 409);
  const expectedTimeout = expectModel('EXPAND', selection, { mode: 'timeout' });
  const timedOut = await generate(page, dialog, note);
  await waitSeen(expectedTimeout);
  expectedTimeout.release.resolve();
  assert.equal(timedOut.status(), 504);
  assert.deepEqual(await fingerprints(admin, note), before);
  const overLimit = await hit(owner, 'post', writing(note.id, 'generate'), {
    ...selectionRequest(note, selection, 'EXPAND'), requestId: randomUUID(),
  });
  assert.equal(overLimit.status(), 429);
  assert.equal(modelCalls.length, 2);
  const rows = await ledger(admin, note);
  assert.equal(rows.length, 2);
  assert(rows.every(row => row.simulated === true && row.state === 'FAILED' && row.operation === 'EXPAND'));
  assert.equal(await body(page).inputValue(), normalized(note.content));
  await alert.waitFor();
  record('模型超时保留选区，失败请求重复提交无扣费重放，月度额度满后拒绝且未再调用');
  return { unchanged: before, ledger: rows };
}

async function updateNote(actor, note, next) {
  return call(actor, 'put', notePath(note.id), { title: note.title, content: next, version: note.version });
}

async function conflicts(admin, owner) {
  const note = await createNote(owner);
  const otherSession = await login(owner.username, owner.password);
  const split = note.content.indexOf('😀') + 1;
  const rejectedRange = await hit(owner, 'post', writing(note.id, 'generate'), {
    version: note.version, startUtf16: split, endUtf16: split + 1, operation: 'REPHRASE', requestId: randomUUID(),
  });
  assert.equal(rejectedRange.status(), 400);
  assert.deepEqual(await ledger(admin, note), []);
  const page = await openEditor(owner, note, 390);
  let dialog = await openWriting(page, note, selection, 'REPHRASE');
  const hold = expectModel('REPHRASE', selection, { mode: 'hold' });
  const pending = generate(page, dialog, note);
  pending.catch(() => {});
  await waitSeen(hold);
  const pendingRows = await ledger(admin, note);
  assert.equal(pendingRows.length, 1);
  assert.equal(pendingRows[0].state, 'PENDING');
  const contending = await hit(otherSession, 'post', writing(note.id, 'generate'), {
    ...selectionRequest(note, selection, 'REPHRASE'), requestId: randomUUID(),
  });
  assert.equal(contending.status(), 429);
  const concurrent = await updateNote(otherSession, note, note.content + '\r\n第二会话已保存');
  const concurrentState = await fingerprints(admin, concurrent);
  hold.release.resolve();
  const stale = await pending;
  assert.equal(stale.status(), 409);
  const rejected = await stale.text();
  assert(!rejected.includes(proposed) && !rejected.includes('candidateId'));
  await dialog.getByRole('alert').waitFor();
  assert.match(await dialog.getByRole('alert').innerText(), /重新|重选|更新|版本/);
  assert.deepEqual(await fingerprints(admin, concurrent), concurrentState);
  await screenshot(page, 'version-conflict');
  record('生成期间第二会话更新笔记，旧结果不返回，页面提示重新定位');

  await page.reload();
  dialog = await openWriting(page, concurrent, selection, 'REPHRASE');
  const previewModel = expectModel('REPHRASE', selection);
  const candidateReceipt = await generate(page, dialog, concurrent);
  await waitSeen(previewModel);
  assert.equal(candidateReceipt.status(), 200);
  const candidate = await candidateReceipt.json();
  await dialog.getByText(proposed, { exact: true }).waitFor();
  const latest = await updateNote(otherSession, concurrent, concurrent.content + '\r\n第二次并发保存');
  const latestState = await fingerprints(admin, latest);
  const apply = await hit(owner, 'post', writing(note.id, 'apply'), { candidateId: candidate.candidateId });
  assert.equal(apply.status(), 409);
  assert.deepEqual(await fingerprints(admin, latest), latestState);
  assert(latest.content.endsWith('第二次并发保存'));
  assert.equal(modelCalls.length, 2);
  const rows = await ledger(admin, latest);
  assert.equal(rows.length, 2);
  record('预览后发生并发保存，确认旧候选请求被拒绝，两个新版本与历史保留');
  return { unchangedAfterStaleGeneration: concurrentState, unchangedAfterStaleApply: latestState, ledger: rows };
}

async function main() {
  await startApi();
  const admin = await login('round145_admin', bootstrap);
  baseline = await call(admin, 'get', '/admin/round145/baseline');
  const schema = withSubmission ? 92 : withReferences ? 91 : 90;
  assert.deepEqual(baseline, { schema, notes: 0, users: 1, libraries: 0, writingCalls: 0 });
  const owner = await account(admin, 'round145_owner');
  await startBrowser();
  if (withReferences) {
    const { verifyReferences } = require('./note-writing-reference-acceptance-e2e.cjs');
    const context = {
      admin, owner, account, call, hit, createNote, selectionRequest, notePath, writing,
      expectModel, waitSeen, openAs, openEditor, openWriting, browserResponse, generate, fingerprint: fingerprints,
      ledger, screenshot, body, button, normalized, record, assertNoStore, digest,
      noteTitle, prefix, selection, suffix, proposed, modelCalls,
    };
    if (withSubmission) {
      context.submission = require('./note-writing-submission-acceptance-e2e.cjs');
      details = { references: await verifyReferences(selected, context) };
    } else {
      details = await verifyReferences(selected, context);
    }
  } else if (selected === '047-01') {
    const peer = await account(admin, 'round145_peer');
    details = await normal(admin, owner, peer);
  } else if (selected === '047-02') {
    details = await failures(admin, owner);
  } else {
    details = await conflicts(admin, owner);
  }
  assert.deepEqual(modelPlans, [], 'All planned model requests went through the adapter');
  assert.deepEqual(fixtureErrors, []);
  assert.deepEqual(browserErrors, []);
}

async function cleanup() {
  await browser?.close();
  await Promise.all(httpContexts.map(context => context.dispose()));
  await preview?.close();
  if (java?.pid && java.exitCode === null && java.signalCode === null) {
    const closed = once(java, 'close').catch(() => {});
    java.kill();
    await Promise.race([closed, delay(5_000)]);
    assert(java.exitCode !== null || java.signalCode !== null, 'Owned Java fixture failed to stop');
  }
  if (model?.listening) {
    const closed = new Promise((resolve, reject) => model.close(error => error ? reject(error) : resolve()));
    model.closeAllConnections();
    await closed;
  }
  if (logStream) await new Promise(resolve => logStream.end(resolve));
}

main().catch(error => {
  failure = tidy(error);
  console.error('FAIL ' + failure);
}).finally(async () => {
  try {
    await cleanup();
  } catch (error) {
    failure ??= tidy(error);
  }
  const result = {
    round,
    recordedAt: new Date().toISOString(),
    status: failure ? 'failed' : 'passed',
    case: {
      id: caseId, status: failure ? 'failed' : 'partial',
      actual: checks.map(check => check.name).join('。'),
      unmet: [withReferences ? '真实获批写作模型仍待联调' : '带授权参考资料的写作和真实获批模型仍待验收'],
    },
    environment: {
      database: 'isolated H2 MySQL mode', schema: baseline?.schema, initialEmptyBaseline: Boolean(baseline),
      browser: 'Microsoft Edge', browserVersion, frontendEntrypointSha256,
      ...(adminEntrypointSha256 ? { adminEntrypointSha256 } : {}),
      model: 'OpenAI-compatible loopback protocol fixture',
    },
    syntheticOnly: true, realLanguageModel: false, languageGenerations: 0,
    checks, browserErrors, fixtureErrors, screenshots, requests, modelCalls, details, error: failure,
  };
  const series = withSubmission ? 'note-writing-submission-acceptance-'
    : withReferences ? 'note-writing-reference-acceptance-' : 'note-writing-acceptance-';
  const destination = path.join(root, 'docs/evidence', series + selected + '-summary.json');
  fs.mkdirSync(path.dirname(destination), { recursive: true });
  fs.writeFileSync(destination, JSON.stringify(result, null, 2) + '\n');
  console.log('EVIDENCE ' + path.relative(root, destination));
  console.log('PRIVATE RUN ' + run);
  if (failure) process.exitCode = 1;
});
