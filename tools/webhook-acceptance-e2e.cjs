const https = require('node:https');
const { createHmac, randomUUID, timingSafeEqual } = require('node:crypto');
const { fs, path, root, assert, setup, openUi, get, change, until, passed, report, run } =
  require('./governance-e2e-support.cjs');

const key = Buffer.from(process.env.KNOWLEDGE_WEBHOOK_SECRET, 'base64url');
const address = 'https://127.0.0.1:8097/events';
const fixture = fs.readFileSync(path.join(root, '.local/parser-fixtures/制度.docx'));
const received = [];
const processed = new Set();
const cases = {};
let failFirst = false;

function valid(body, timestamp, signature) {
  if (!/^\d+$/.test(timestamp ?? '') || Math.abs(Date.now() / 1000 - Number(timestamp)) > 300 ||
      !/^v1=[0-9a-f]{64}$/.test(signature ?? '')) return false;
  const digest = createHmac('sha256', key).update(timestamp + '.').update(body).digest();
  return timingSafeEqual(digest, Buffer.from(signature.slice(3), 'hex'));
}

function receive(req, res) {
  if (req.method !== 'POST' || req.url !== '/events') return res.writeHead(404).end();
  const chunks = [];
  req.on('data', chunk => chunks.push(chunk));
  req.on('end', () => {
    const body = Buffer.concat(chunks);
    const timestamp = req.headers['x-knowledge-timestamp'];
    const signature = req.headers['x-knowledge-signature'];
    if (!valid(body, timestamp, signature)) {
      received.push({ status: 401 });
      return res.writeHead(401).end();
    }
    const event = JSON.parse(body);
    const duplicate = processed.has(event.eventId);
    processed.add(event.eventId);
    const status = failFirst && !duplicate ? 500 : 200;
    received.push({ event, body, timestamp, contentType: req.headers['content-type'], status, duplicate, arrived: Date.now() });
    return res.writeHead(status).end();
  });
}

async function subscription(ctx, enabled) {
  const route = '/api/admin/webhooks/' + ctx.library;
  const current = await get(ctx.owner, route);
  return (await (await change(ctx.owner, 'put', route, { enabled, version: current.version })).json());
}

function deliveries(ctx) {
  return get(ctx.owner, '/api/admin/webhooks/' + ctx.library + '/deliveries');
}

async function uploadDocx(ctx, filename) {
  const response = await ctx.editor.context.post('/api/libraries/' + ctx.library + '/documents', {
    headers: ctx.editor.headers,
    multipart: { file: { name: filename, mimeType: 'application/octet-stream', buffer: fixture } },
  });
  assert.equal(response.status(), 200);
  const id = (await response.json()).id;
  await until(async () => (await get(ctx.editor, '/api/tasks')).some(row =>
    row.documentId === id && row.state === 'SUCCEEDED'), 'real parser completed initial document');
  return id;
}

async function audit(ctx, action, type, id) {
  return (await get(ctx.owner, '/api/admin/audit')).some(row =>
    row.action === action && row.resourceType === type && row.resourceId === String(id));
}

async function normal() {
  const ctx = await setup('accept06801');
  assert.deepEqual(await deliveries(ctx), []);
  const page = await openUi();
  await page.getByText('管理与更多', { exact: true }).click();
  await page.getByRole('button', { name: '事件回调', exact: true }).click();
  await page.getByRole('combobox', { name: '选择有管理权限的知识库' }).click();
  await page.locator('.ant-select-dropdown:visible').getByText('提醒策略验证库', { exact: true }).click();
  await page.getByRole('button', { name: '启用回调', exact: true }).click();
  await page.locator('.ant-tag').getByText('回调已启用', { exact: true }).waitFor();
  const id = await uploadDocx(ctx, '回调验收资料.docx');
  await until(async () => (await deliveries(ctx))[0]?.state === 'SUCCEEDED', 'parse notification delivered');
  const rows = await deliveries(ctx);
  assert.equal(rows.length, 1);
  const event = received[0];
  assert.equal(event.status, 200);
  assert.equal(event.contentType, 'application/json');
  assert.deepEqual(Object.keys(event.event).sort(), ['eventId','libraryId','occurredAt','schemaVersion','type']);
  assert.equal(event.event.schemaVersion, 1);
  assert.equal(event.event.type, 'DOCUMENT_PARSE_SUCCEEDED');
  assert.equal(event.event.eventId, rows[0].eventId);
  assert.equal(event.event.libraryId, ctx.library);
  assert.equal(Date.parse(event.event.occurredAt), Date.parse(rows[0].occurredAt));
  assert.match(event.timestamp, /^\d+$/);
  assert.ok(await audit(ctx, 'WEBHOOK_ENABLED', 'LIBRARY', ctx.library));
  assert.ok(await audit(ctx, 'PARSE_SUCCEEDED', 'DOCUMENT', id));
  await page.getByText('资料解析成功', { exact: true }).waitFor();
  await page.getByText('已送达', { exact: true }).waitFor();
  await page.screenshot({ path: path.join(root, 'docs/evidence/webhook-acceptance-delivered.png'), animations: 'disabled' });
  assert.equal((await subscription(ctx, false)).active, false);
  cases['TC-068-01'] = { status: 200, eventId: event.event.eventId, type: event.event.type, fields: 5, signatureVerified: true };
  passed('TC-068-01 网页启用回调，真实解析完成后发送签名通知，五字段载荷与投递记录一致');
}

async function rejected() {
  const ctx = await setup('accept06802');
  const route = '/api/admin/webhooks/' + ctx.library;
  const joined = await ctx.owner.context.put(route, {
    headers: ctx.owner.headers, data: { enabled: true, version: 0, destination: 'https://127.0.0.1:8097/unapproved' },
  });
  assert.equal(joined.status(), 400);
  assert.equal((await get(ctx.owner, route)).enabled, false);
  assert.deepEqual(await deliveries(ctx), []);
  const processedBefore = processed.size;
  const body = JSON.stringify({ eventId: randomUUID(), schemaVersion: 1, type: 'DOCUMENT_PARSE_SUCCEEDED',
    occurredAt: new Date().toISOString(), libraryId: ctx.library });
  const forgedStatus = await new Promise((resolve, reject) => {
    const req = https.request(address, {
      method: 'POST', ca: fs.readFileSync(process.env.WEBHOOK_TEST_CERT),
      headers: { 'Content-Type': 'application/json', 'X-Knowledge-Timestamp': String(Math.floor(Date.now() / 1000)),
        'X-Knowledge-Signature': 'v1=' + '0'.repeat(64) },
    }, response => { response.resume(); resolve(response.statusCode); });
    req.setTimeout(5000, () => req.destroy(new Error('Receiver verification timed out')));
    req.once('error', reject).end(body);
  });
  assert.equal(forgedStatus, 401);
  assert.equal(processed.size, processedBefore);
  assert.ok(!await audit(ctx, 'WEBHOOK_ENABLED', 'LIBRARY', ctx.library));
  cases['TC-068-02'] = { forgedStatus, attemptedDestinationOverrideStatus: 400, enabled: false, queued: 0 };
  passed('TC-068-02 接收端拒绝伪造签名，管理接口拒绝覆盖固定回调地址且不入队');
}

async function retry() {
  const ctx = await setup('accept06803');
  assert.deepEqual(await deliveries(ctx), []);
  assert.equal((await subscription(ctx, true)).active, true);
  failFirst = true;
  const start = received.length;
  await uploadDocx(ctx, '重试验收资料.docx');
  let waiting;
  await until(async () => {
    waiting = (await deliveries(ctx))[0];
    return waiting?.state === 'RETRY_WAIT';
  }, 'HTTP 500 schedules a retry');
  assert.equal(waiting.lastHttpStatus, 500);
  assert.equal(waiting.totalAttempts, 1);
  await until(async () => (await deliveries(ctx))[0]?.state === 'SUCCEEDED', 'HTTP 200 settles the retry');
  const [final] = await deliveries(ctx);
  const events = received.slice(start);
  assert.deepEqual(events.map(row => row.status), [500,200]);
  assert.deepEqual(events[0].body, events[1].body);
  assert.equal(events[0].event.eventId, final.eventId);
  assert.equal(waiting.eventId, final.eventId);
  assert.equal(final.totalAttempts, 2);
  assert.deepEqual(events.map(row => row.duplicate), [false,true]);
  assert.equal(processed.size, 2);
  assert.ok(events[1].arrived - events[0].arrived >= 4500);
  await subscription(ctx, false);
  cases['TC-068-03'] = { statuses: [500,200], eventId: final.eventId, attempts: final.totalAttempts,
    samePayload: true, processedOnce: true, retryDelayMs: events[1].arrived - events[0].arrived };
  passed('TC-068-03 首次500后自动重投，编号及请求体一致，接收端仅处理一次');
}

async function main() {
  assert.equal(key.length, 32);
  const server = https.createServer({ cert: fs.readFileSync(process.env.WEBHOOK_TEST_CERT),
    key: fs.readFileSync(process.env.WEBHOOK_TEST_KEY) }, receive);
  await new Promise((resolve, reject) => server.once('error', reject).listen(8097, '127.0.0.1', resolve));
  try {
    await normal();
    await rejected();
    await retry();
    report('webhook-acceptance', { cases, transport: 'isolated local HTTPS receiver' });
  } finally {
    await new Promise(resolve => { server.close(resolve); server.closeAllConnections(); });
  }
}

run(main, 'webhook-acceptance');
