const { randomUUID } = require('node:crypto');
const { assert, fs, path, root, password, setup, get, change, upload, openUi, until, passed, report, run } =
  require('./governance-e2e-support.cjs');

const prefix = '/api/open/v1';
const fixture = fs.readFileSync(path.join(root, '.local/parser-fixtures/制度.docx'));
const observed = {};

async function init(test, scopes) {
  const ctx = await setup(test);
  const issued = await (await change(ctx.editor, 'post', '/api/api-credentials', {
    name: test, scopes, libraryIds: [ctx.library], expiresAt: new Date(Date.now() + 3600000).toISOString(),
  })).json();
  const headers = { Authorization: 'Bearer ' + issued.secret };
  const client = ctx.owner.context;
  const base = prefix + '/libraries/' + ctx.library;
  assert.deepEqual(issued.credential.libraryIds, [ctx.library]);
  assert.deepEqual([...issued.credential.scopes].sort(), [...scopes].sort());
  return {
    ...ctx, client, base, headers, credential: issued.credential.id,
    revoke: () => change(ctx.editor, 'post', '/api/api-credentials/' + issued.credential.id + '/revoke', { version: 0 }),
    upload: (id, name, data) => client.post(base + '/documents', {
      headers: { ...headers, 'Idempotency-Key': id },
      multipart: { file: { name, mimeType: 'application/octet-stream', buffer: data } },
    }),
  };
}

async function payload(response, status = 200) {
  assert.equal(response.status(), status, response.url());
  const body = await response.json();
  assert.equal(body.apiVersion, 'v1');
  return status === 200 ? body.data : body;
}

async function state(ctx) {
  return (await get(ctx.owner, '/api/libraries')).find(item => item.id === ctx.library);
}

async function documents(ctx) {
  return get(ctx.editor, '/api/libraries/' + ctx.library + '/documents');
}

async function audit(ctx, action) {
  return (await get(ctx.owner, '/api/admin/audit')).filter(item =>
    item.action === 'API_V1_' + action && String(item.resourceId) === ctx.credential);
}

async function mainFlow() {
  const id = 'TC-066-01';
  const ctx = await init('accept06601', ['DOCUMENT_UPLOAD', 'DOCUMENT_READ', 'SEARCH']);
  const result = await payload(await ctx.upload(randomUUID(), '验收差旅制度.docx', fixture));
  assert.equal(result.libraryId, ctx.library);
  assert.equal(result.status, 'DRAFT');
  assert.equal(result.parseState, 'QUEUED');
  const route = ctx.base + '/documents/' + result.documentId;
  const first = await payload(await ctx.client.get(route + '/processing', { headers: ctx.headers }));
  assert.ok(first.task.id > 0);
  assert.equal(first.task.documentId, result.documentId);
  let complete;
  await until(async () => {
    complete = await payload(await ctx.client.get(route + '/processing', { headers: ctx.headers }));
    return complete.task.state === 'SUCCEEDED';
  }, 'API initial parse completed');
  assert.equal(complete.parseState, 'READY');
  assert.equal(complete.task.id, first.task.id);
  assert.deepEqual(Object.keys(complete.task).sort(), ['attempts','documentId','id','state','updatedAt','version']);
  const webpageTask = (await get(ctx.editor, '/api/tasks')).find(task => task.id === first.task.id);
  assert.equal(webpageTask.state, complete.task.state);
  assert.equal(webpageTask.documentId, result.documentId);
  const browser = await openUi(ctx.editorName, password);
  await browser.getByRole('button', { name: '处理任务', exact: true }).click();
  await browser.getByText('验收差旅制度', { exact: true }).first().waitFor();
  await browser.screenshot({ path: path.join(root, 'docs/evidence/open-knowledge-acceptance-task.png') });
  const detail = await get(ctx.editor, '/api/documents/' + result.documentId);
  await change(ctx.editor, 'post', '/api/documents/' + result.documentId + '/transition', { action: 'submit', version: detail.version });
  await change(ctx.owner, 'post', '/api/documents/' + result.documentId + '/transition', { action: 'approve', version: detail.version + 1 });
  const query = 'libraryId=' + ctx.library + '&q=' + encodeURIComponent('差旅住宿上限') + '&mode=exact';
  const found = await payload(await ctx.client.get(prefix + '/search?' + query, { headers: ctx.headers }));
  const onWeb = await get(ctx.editor, '/api/search/fulltext?' + query);
  assert.deepEqual(found.items.map(item => item.id), [result.documentId]);
  assert.deepEqual(onWeb.items.map(item => item.id), [result.documentId]);
  assert.equal((await audit(ctx, 'DOCUMENT_WRITTEN')).length, 1);
  assert.ok((await audit(ctx, 'DOCUMENT_PROCESSING_READ')).length >= 2);
  observed[id] = { documentId: result.documentId, taskId: first.task.id, parseState: complete.parseState };
  await ctx.revoke();
  passed(id + ' 通过API上传、查询任务并检索，任务编号和搜索结果与网页一致');
}

async function unauthorized() {
  const id = 'TC-066-02';
  const ctx = await init('accept06602', ['DOCUMENT_READ']);
  const b = (await (await change(ctx.owner, 'post', '/api/libraries', { name: '隔离B库', description: '' })).json()).id;
  await change(ctx.owner, 'put', '/api/libraries/' + b + '/members', { userId: ctx.editorId, role: 'EDITOR' });
  const document = await upload(ctx.editor, ctx.owner, b, '合成B库资料');
  assert.equal((await ctx.editor.context.get('/api/documents/' + document)).status(), 200);
  const route = prefix + '/libraries/' + b + '/documents/' + document;
  const absent = await payload(await ctx.client.get(ctx.base + '/documents/9223372036854775807', { headers: ctx.headers }), 404);
  for (const suffix of ['', '/processing']) {
    const denied = await payload(await ctx.client.get(route + suffix, { headers: ctx.headers }), 404);
    assert.deepEqual(denied, absent);
    assert.deepEqual(Object.keys(denied).sort(), ['apiVersion','code','message']);
  }
  assert.equal((await audit(ctx, 'DOCUMENT_READ')).length, 0);
  assert.equal((await audit(ctx, 'DOCUMENT_PROCESSING_READ')).length, 0);
  observed[id] = { status: 404, matchesUnknownDocument: true };
  await ctx.revoke();
  passed(id + ' A库凭据访问B库正文和任务返回统一404，错误不包含资料元数据');
}

async function compatibility() {
  const id = 'TC-066-03';
  const ctx = await init('accept06603', ['KNOWLEDGE_ASK']);
  for (const data of [{}, { title: '合成标题', futureField: true }]) {
    const error = await payload(await ctx.client.post(ctx.base + '/conversations', {
      headers: { ...ctx.headers, 'Idempotency-Key': randomUUID() }, data,
    }), 400);
    assert.match(error.message, /title/);
  }
  assert.deepEqual(await get(ctx.editor, '/api/conversations'), []);
  assert.equal((await audit(ctx, 'CONVERSATION_CREATED')).length, 0);
  observed[id] = { missingFieldStatus: 400, unknownFieldStatus: 400 };
  await ctx.revoke();
  passed(id + ' 缺必填字段和未知字段按V1契约返回明确400');
}

async function duplicateUpload() {
  const id = 'TC-069-01';
  const ctx = await init('accept06901', ['DOCUMENT_UPLOAD', 'DOCUMENT_READ']);
  const before = (await state(ctx)).usedBytes;
  const key = randomUUID();
  const [first, second] = await Promise.all([ctx.upload(key, '重复验收.docx', fixture), ctx.upload(key, '重复验收.docx', fixture)]);
  const replies = await Promise.all([payload(first), payload(second)]);
  assert.deepEqual(replies.map(x => x.replayed).sort(), [false,true]);
  assert.deepEqual({ ...replies[0], replayed: false }, { ...replies[1], replayed: false });
  const route = ctx.base + '/documents/' + replies[0].documentId + '/processing';
  const tasks = await Promise.all([ctx.client.get(route, { headers: ctx.headers }), ctx.client.get(route, { headers: ctx.headers })]);
  const taskIds = await Promise.all(tasks.map(async res => (await payload(res)).task.id));
  assert.equal(taskIds[0], taskIds[1]);
  assert.equal((await documents(ctx)).length, 1);
  assert.equal((await get(ctx.editor, '/api/tasks')).length, 1);
  assert.equal((await state(ctx)).usedBytes - before, fixture.length);
  assert.equal((await audit(ctx, 'DOCUMENT_WRITTEN')).length, 1);
  assert.equal((await audit(ctx, 'WRITE_REPLAYED')).length, 1);
  observed[id] = { documentId: replies[0].documentId, taskId: taskIds[0], chargedBytes: fixture.length };
  await ctx.revoke();
  passed(id + ' 并发相同上传共享文档及解析任务，只计一次存储');
}

async function uploadConflict() {
  const id = 'TC-069-02';
  const ctx = await init('accept06902', ['DOCUMENT_UPLOAD', 'DOCUMENT_READ']);
  const key = randomUUID(), original = Buffer.from('合成原文');
  const first = await payload(await ctx.upload(key, '冲突验收.txt', original));
  const conflict = await payload(await ctx.upload(key, '冲突验收.txt', Buffer.from('合成替换')), 409);
  assert.equal(conflict.code, 'CONFLICT');
  const after = await payload(await ctx.client.get(ctx.base + '/documents/' + first.documentId, { headers: ctx.headers }));
  const web = await get(ctx.editor, '/api/documents/' + first.documentId);
  assert.equal(after.version, first.version);
  assert.equal(after.content, original.toString());
  assert.equal(web.content, after.content);
  assert.equal((await documents(ctx)).length, 1);
  assert.equal((await state(ctx)).usedBytes, original.length);
  assert.equal((await audit(ctx, 'DOCUMENT_WRITTEN')).length, 1);
  observed[id] = { status: 409, documentId: first.documentId, version: after.version };
  await ctx.revoke();
  passed(id + ' 同一幂等键更换内容返回409，正文、版本和存储计量保持一致');
}

async function rateLimit() {
  const id = 'TC-069-03';
  const ctx = await init('accept06903', ['LIBRARY_READ']);
  const untilBoundary = 60000 - Date.now() % 60000;
  if (untilBoundary < 12000) await new Promise(resolve => setTimeout(resolve, untilBoundary + 250));
  const started = Date.now();
  for (let i = 0; i < 60; i++) {
    const items = await payload(await ctx.client.get(prefix + '/libraries', { headers: ctx.headers }));
    assert.deepEqual(items.map(item => item.id), [ctx.library]);
  }
  const rejected = await ctx.client.get(prefix + '/libraries', { headers: ctx.headers });
  assert.equal(Math.floor(started / 60000), Math.floor(Date.now() / 60000));
  assert.equal(rejected.headers()['retry-after'], '60');
  assert.equal((await payload(rejected, 429)).code, 'RATE_LIMITED');
  assert.equal((await audit(ctx, 'LIBRARIES_READ')).length, 60);
  observed[id] = { admitted: 60, rejectedStatus: 429, retryAfterSeconds: 60, durationMs: Date.now() - started };
  await ctx.revoke();
  passed(id + ' 同一服务凭据前60次正常，第61次429并返回Retry-After');
}

async function main() {
  await mainFlow();
  await unauthorized();
  await compatibility();
  await duplicateUpload();
  await uploadConflict();
  await rateLimit();
  report('open-knowledge-acceptance', { cases: observed, fixtureIsolation: 'fresh library, account and credential per case' });
}

run(main, 'open-knowledge-acceptance');
