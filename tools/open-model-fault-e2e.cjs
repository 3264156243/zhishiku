const https = require('node:https');
const { randomUUID } = require('node:crypto');
const { assert, fs, path, root, setup, upload, change, get, until, passed, report, run } =
  require('./governance-e2e-support.cjs');

const providerModel = 'fixture-model';
const observed = {};
let mode = 'success';
const arrivals = [];
const held = new Set();
let timeoutConnectionClosed = false;

function reply(response, invalidCitation = false) {
  const message = { status: 'answered', answer: '合成资料答复', citations: [invalidCitation ? 99 : 1] };
  response.writeHead(200, { 'Content-Type': 'application/json' });
  response.end(JSON.stringify({
    id: 'fixture-' + randomUUID(), model: providerModel,
    choices: [{ finish_reason: 'stop', message: { content: JSON.stringify(message) } }],
    usage: { prompt_tokens: 31, completion_tokens: 7 },
  }));
}

function provider(request, response) {
  if (request.method !== 'POST' || request.url !== '/v1/chat/completions' ||
      request.headers.authorization !== 'Bearer fixture-only') {
    response.writeHead(400).end();
    return;
  }
  const behavior = mode;
  request.resume();
  request.on('end', () => {
    arrivals.push(behavior);
    if (behavior === 'timeout') {
      response.on('close', () => { timeoutConnectionClosed = true; });
    } else if (behavior === 'hold') {
      held.add(response);
      response.on('close', () => held.delete(response));
    } else if (behavior === 'unavailable') {
      response.writeHead(503).end('synthetic provider error text');
    } else {
      reply(response, behavior === 'invalidCitation');
    }
  });
}

async function main() {
  const server = https.createServer({
    pfx: fs.readFileSync(process.env.ZHIXU_TEST_PROVIDER_PFX), passphrase: 'fixture-only',
  }, provider);
  await new Promise((resolve, reject) => server.once('error', reject).listen(8848, '127.0.0.1', resolve));
  try {
    const ctx = await setup('openmodelfault');
    assert.equal(ctx.library, Number(fs.readFileSync(path.join(root, '.local/e2e-answer-library-id'), 'utf8')));
    const document = await upload(ctx.editor, ctx.owner, ctx.library, '差旅合成资料');
    await change(ctx.owner, 'put', '/api/admin/model-usage/accounts/' + ctx.editorId + '/quota',
      { version: 0, monthlyTokens: null, maxConcurrent: 2 });
    const issued = await (await change(ctx.editor, 'post', '/api/api-credentials', {
      name: '开放模型合成联调', scopes: ['KNOWLEDGE_ASK'], libraryIds: [ctx.library],
      expiresAt: new Date(Date.now() + 3600000).toISOString(),
    })).json();
    const auth = { Authorization: 'Bearer ' + issued.secret };
    const base = '/api/open/v1/libraries/' + ctx.library + '/conversations';
    const send = async (route, data, key = randomUUID()) => ctx.editor.context.post(route, {
      headers: { ...auth, 'Idempotency-Key': key }, data,
    });
    async function expect(response, status, code) {
      assert.equal(response.status(), status, response.url());
      const result = await response.json();
      assert.equal(result.apiVersion, 'v1');
      if (code) assert.equal(result.code, code);
      assert.ok(!JSON.stringify(result).includes('synthetic provider error text'));
      return result;
    }
    const create = async title => base + '/' + (await expect(await send(base, { title }), 200)).data.id;
    const ask = (route, key, version = 0) => send(route + '/turns', { question: '差旅', version }, key);
    const detail = async route => (await expect(await ctx.editor.context.get(route, { headers: auth }), 200)).data;
    const quota = () => get(ctx.owner, '/api/admin/model-usage/accounts/' + ctx.editorId + '/quota');
    async function usage() {
      const now = Date.now();
      const query = new URLSearchParams({ from: new Date(now - 3600000).toISOString(),
        until: new Date(now + 30000).toISOString(), userId: String(ctx.editorId), size: '50' });
      return get(ctx.owner, '/api/admin/model-usage?' + query);
    }
    const first = await create('故障恢复验证');
    for (const [behavior, status, code] of [
      ['unavailable', 502, 'MODEL_CALL_FAILED'],
      ['invalidCitation', 502, 'MODEL_CALL_FAILED'],
      ['timeout', 504, 'MODEL_CALL_TIMEOUT'],
    ]) {
      mode = behavior;
      const key = randomUUID();
      const order = arrivals.length;
      await expect(await ask(first, key), status, code);
      assert.equal(arrivals.length, order + 1);
      assert.equal((await detail(first)).conversation.version, 0);
      await expect(await ask(first, key), 409, 'CONFLICT');
      assert.equal(arrivals.length, order + 1);
      assert.equal((await quota()).inFlight, 0);
      observed[behavior] = { status, upstreamCalls: 1, replayStatus: 409, turnCount: 0 };
    }
    await until(async () => timeoutConnectionClosed, 'timeout closes upstream HTTPS connection');
    const failed = await usage();
    assert.equal(failed.summary.failed, 3);
    assert.equal(failed.summary.unreportedProviderCalls, 2);
    assert.equal(failed.items.filter(item => item.inputTokens === null && item.outputTokens === null).length, 2);
    const receiptedFailure = failed.items.find(item => item.inputTokens !== null);
    assert.equal(receiptedFailure.state, 'FAILED');
    assert.equal(receiptedFailure.inputTokens, '31');
    assert.equal(receiptedFailure.outputTokens, '7');
    passed('HTTPS 503、无效引用和超时均拒绝写入。超时关闭上游连接，无回执保留未知用量');

    const second = await create('并发会话乙');
    const third = await create('并发会话丙');
    const shared = randomUUID(), other = randomUUID(), quotaKey = randomUUID();
    mode = 'hold';
    const before = arrivals.length;
    const a = ask(first, shared);
    const b = ask(second, other);
    const results = Promise.all([a, b]);
    results.catch(() => {});
    try {
      await until(async () => held.size === 2, 'two concurrent provider calls');
      assert.equal((await quota()).inFlight, 2);
      await expect(await ask(third, quotaKey), 429, 'RATE_LIMITED');
      await expect(await ask(first, randomUUID()), 429, 'RATE_LIMITED');
      const retries = await Promise.all(Array.from({ length: 8 }, () => ask(first, shared)));
      for (const res of retries) {
        await expect(res, 429, 'RATE_LIMITED');
        assert.equal(res.headers()['retry-after'], '1');
      }
      assert.equal(arrivals.length, before + 2);
      assert.equal((await detail(first)).conversation.version, 0);
    } finally {
      for (const response of held) reply(response);
    }
    for (const res of await results) {
      const answer = (await expect(res, 200)).data;
      assert.equal(answer.turns.length, 1);
      assert.equal(answer.turns[0].engine, providerModel);
      assert.equal(answer.turns[0].evidence[0].documentId, document);
    }
    mode = 'success';
    const replay = (await expect(await ask(first, shared), 200)).data;
    assert.equal(replay.turns.length, 1);
    assert.equal(arrivals.length, before + 2);
    assert.equal((await expect(await ask(third, quotaKey), 200)).data.turns.length, 1);
    assert.equal(arrivals.length, before + 3);
    assert.equal((await quota()).inFlight, 0);
    const final = await usage();
    assert.equal(final.summary.calls, 6);
    assert.equal(final.summary.pending, 0);
    assert.equal(final.summary.succeeded, 3);
    assert.equal(final.summary.reportedCalls, 4);
    observed.concurrency = { simultaneousUpstream: 2, duplicateRequests: 8, duplicateStatus: 429,
      retryAfterSeconds: 1, upstreamCallsAfterRecovery: 3, successfulTurns: 3, ledgerPending: 0 };
    passed('双会话并发仅两次上游调用，八次同键重试不重复调用，配额释放后原键可恢复');
    mode = 'hold';
    const cancelled = ask(first, randomUUID(), 1);
    cancelled.catch(() => {});
    await until(async () => held.size === 1, 'provider call awaiting credential revocation');
    await change(ctx.editor, 'post', '/api/api-credentials/' + issued.credential.id + '/revoke',
      { version: issued.credential.version });
    await expect(await cancelled, 401, 'INVALID_CREDENTIAL');
    await until(async () => held.size === 0, 'revocation closes upstream HTTPS connection');
    assert.equal((await get(ctx.editor, '/api/conversations/' + first.split('/').at(-1))).turns.length, 1);
    assert.equal((await quota()).inFlight, 0);
    const revokedUsage = await usage();
    assert.equal(revokedUsage.summary.calls, 7);
    assert.equal(revokedUsage.summary.failed, 4);
    assert.equal(revokedUsage.summary.unreportedProviderCalls, 3);
    observed.revocation = { status: 401, upstreamConnectionClosed: true, newTurns: 0 };
    passed('等待期间撤销凭据返回401并关闭上游连接，原回答保留，失败调用记为未知用量');
    report('open-model-fault', { cases: observed, provider: 'local synthetic HTTPS', ledger: revokedUsage.summary });
  } finally {
    await new Promise(resolve => { server.close(resolve); server.closeAllConnections(); });
  }
}

run(main, 'open-model-fault');
