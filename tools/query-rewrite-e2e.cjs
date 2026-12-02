const https = require('node:https');
const { randomUUID } = require('node:crypto');
const { fs, path, root, assert, password, setup, change, get, openUi, until, passed, report, run } =
  require('./governance-e2e-support.cjs');

const fixture = Boolean(process.env.ZHIXU_TEST_PROVIDER_PFX);
const observed = [];
let unsupportedRewrite = false;
let waitForSourceChange = false;
let heldRewrite;
const question = '正式员工 培训补贴';
const followUp = '那实习生呢？';
const followTitle = '实习生培训补贴';
const output = '583';
const contractQuestion = '公司有入职合同吗';
const contractTitle = '入职合同';

async function startProvider() {
  const server = https.createServer({
    pfx: fs.readFileSync(process.env.ZHIXU_TEST_PROVIDER_PFX), passphrase: 'fixture-only',
  }, async (request, response) => {
    if (request.url !== '/v1/chat/completions' || request.headers.authorization !== 'Bearer fixture-only') {
      response.writeHead(400).end();
      return;
    }
    const body = [];
    for await (const chunk of request) body.push(chunk);
    const input = JSON.parse(Buffer.concat(body).toString('utf8'));
    const user = input.messages[1].content;
    const rewrite = input.messages[0].content.includes('企业知识库助手的意图规划器');
    observed.push({ rewrite, input: rewrite ? JSON.parse(user) : user });
    if (rewrite && waitForSourceChange) {
      heldRewrite = response;
      return;
    }
    const data = rewrite
      ? unsupportedRewrite ? { intent: 'ANSWER', queries: [5], clarification: null } : {
        intent: 'ANSWER',
        queries: [observed.at(-1).input.question === followUp ? '实习生 培训补贴'
          : observed.at(-1).input.question === contractQuestion ? '入职合同' : observed.at(-1).input.question],
        clarification: null,
      }
      : { status: 'answered',
        answer: user.includes(contractTitle) ? '有。入职时应签署劳动合同。'
          : user.includes(followTitle) ? '实习生培训补贴为每人每次 583 元。' : '正式员工培训补贴为每人每次 729 元。',
        citations: [1] };
    const id = 'query-fixture-' + randomUUID();
    const model = 'fixture-model';
    const usage = { prompt_tokens: 51, completion_tokens: 12 };
    const content = JSON.stringify(data);
    if (input.stream) {
      response.writeHead(200, { 'Content-Type': 'text/event-stream' });
      const events = [
        JSON.stringify({ id, model, choices: [{ index: 0, delta: { content }, finish_reason: 'stop' }] }),
        JSON.stringify({ id, model, choices: [], usage }),
        '[DONE]',
      ];
      response.end(events.map(event => 'data: ' + event + '\n\n').join(''));
    } else {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify({ id, model, usage, choices: [{ finish_reason: 'stop', message: { content } }] }));
    }
  });
  await new Promise((resolve, reject) => server.once('error', reject).listen(8848, '127.0.0.1', resolve));
  return server;
}

async function main() {
  const server = fixture ? await startProvider() : null;
  try {
    const { owner, editor, editorId, editorName, library } = await setup('query_rewrite');
    assert.equal(library, Number(fs.readFileSync(path.join(root, '.local/e2e-answer-library-id'), 'ascii')));
    async function publish(title, text) {
      const response = await editor.context.post(`/api/libraries/${library}/documents`, {
        headers: editor.headers, multipart: { file: { name: title + '.txt', mimeType: 'text/plain', buffer: Buffer.from(text) } },
      });
      assert.equal(response.status(), 200);
      const { id } = await response.json();
      await change(editor, 'post', `/api/documents/${id}/transition`, { version: 0, action: 'submit' });
      await change(owner, 'post', `/api/documents/${id}/transition`, { version: 1, action: 'approve' });
      return id;
    }
    const firstSource = await publish('正式员工培训补贴', '这是合成测试制度。正式员工每次参加培训可领取培训补贴 729 元。');
    const source = await publish(followTitle, '这是合成测试制度。实习生每次参加培训可领取培训补贴 583 元。');
    const contract = await publish(contractTitle, '这是合成测试制度。新员工入职时，应签署劳动合同。');
    const conversation = await (await change(editor, 'post', '/api/conversations/scoped', {
      libraryIds: [library], title: '培训补贴追问核对',
    })).json();
    const base = `/api/conversations/${conversation.id}`;
    const ask = async (version, question, requestId = randomUUID()) =>
      (await (await change(editor, 'post', base + '/turns', { version, requestId, question })).json()).turns.at(-1);
    const first = await ask(0, question);
    assert.match(first.answer, /729/);
    assert.equal(first.evidence[0].documentId, firstSource);

    const page = await openUi(editorName, password);
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.getByRole('button', { name: '知识问答', exact: true }).click();
    await page.getByRole('button', { name: '培训补贴追问核对', exact: true }).click();
    await page.getByLabel('问题或检索关键词').fill(followUp);
    await page.getByRole('button', { name: '发送问题' }).click();
    const turn = page.locator('.conversation-turn').filter({ has: page.getByRole('heading', { name: followUp, exact: true }) });
    await turn.getByLabel('回答正文', { exact: true }).getByText(new RegExp(output)).waitFor({ timeout: 60000 });
    const result = (await get(editor, base)).turns.at(-1);
    assert.equal(result.question, followUp);
    assert.equal(result.evidence[0].documentId, source);
    assert.equal(result.context.retainedTurns, 1);
    assert.equal(await turn.getByRole('list', { name: '资料摘录' }).count(), 0);
    await turn.getByRole('button', { name: followTitle, exact: true }).click();
    const reader = page.getByRole('dialog', { name: '引用原文', exact: true });
    await reader.locator('[data-citation-highlight]').waitFor();
    await reader.locator('.ant-drawer-close').click();
    await turn.getByText('资料摘录与重试', { exact: true }).click();
    await turn.getByRole('list', { name: '资料摘录' }).getByText(/583/).waitFor();
    await turn.getByText('资料摘录与重试', { exact: true }).click();
    const suffix = fixture ? 'fixture' : 'live';
    await page.screenshot({ path: path.join(root, `docs/evidence/natural-question-${suffix}-desktop.png`), animations: 'disabled' });
    await page.setViewportSize({ width: 390, height: 844 });
    await turn.scrollIntoViewIfNeeded();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth + 1), false);
    await page.screenshot({ path: path.join(root, `docs/evidence/natural-question-${suffix}-mobile.png`), animations: 'disabled' });
    assert.deepEqual(errors, []);
    passed('网页追问用正确资料生成 583 元的答案，摘录默认收起，原文可一键定位且移动端不溢出');

    const now = Date.now();
    const usageFilter = new URLSearchParams({ from: new Date(now - 3600000).toISOString(),
      until: new Date(now + 60000).toISOString(), userId: String(editorId), size: '50' });
    const usage = () => get(owner, '/api/admin/model-usage?' + usageFilter);
    const calls = await usage();
    assert.equal(calls.summary.providerCalls, 4);
    assert.deepEqual(calls.items.map(item => item.stage), ['GENERATION', 'QUERY_REWRITE', 'GENERATION', 'QUERY_REWRITE']);
    assert.ok(calls.items.every(item => item.state === 'SUCCEEDED'));
    assert.equal(calls.summary.reportedCalls, 4);
    passed('首问和追问均先理解再检索，生成与改写分别保存用量回执');
    if (fixture) {
      assert.deepEqual(observed.map(call => call.rewrite), [true, false, true, false]);
      assert.deepEqual(observed[2].input, { priorQuestions: [question], question: followUp });
      assert.ok(observed[3].input.includes(followTitle) && observed[3].input.includes(followUp));
      assert.ok(!observed[3].input.includes('729 元'));
      unsupportedRewrite = true;
      const replay = randomUUID();
      const recovered = await ask(2, question, replay);
      assert.equal(recovered.evidence[0].documentId, firstSource);
      await ask(2, question, replay);
      const after = await usage();
      assert.equal(after.summary.providerCalls, 6);
      assert.equal(after.items.find(item => item.stage === 'QUERY_REWRITE').state, 'FAILED');
      passed('格式异常回退原问题，失败回执仍入账且重复请求不再外发');
      const quota = '/api/admin/model-usage/accounts/' + editorId + '/quota';
      const policy = await get(owner, quota);
      await change(owner, 'put', quota, { version: policy.version, monthlyTokens: 100000, maxConcurrent: 1 });
      const rejected = await editor.context.post(base + '/turns', {
        headers: editor.headers, data: { version: 3, requestId: randomUUID(), question },
      });
      assert.equal(rejected.status(), 409);
      assert.equal((await usage()).summary.providerCalls, 6);
      passed('模型适配器无可信预占上限时，月度配额阻止调用，改写也未绕行');
      const limited = await get(owner, quota);
      await change(owner, 'put', quota, { version: limited.version, monthlyTokens: null, maxConcurrent: 1 });
      waitForSourceChange = true;
      const pending = editor.context.post(base + '/turns', {
        headers: editor.headers, data: { version: 3, requestId: randomUUID(), question: followUp },
      });
      const prior = await get(owner, `/api/documents/${firstSource}`);
      await until(() => Boolean(heldRewrite), 'provider is waiting during query rewrite');
      try {
        await change(owner, 'delete', `/api/documents/${firstSource}?version=${prior.version}`);
        const response = await pending;
        assert.ok([404, 409].includes(response.status()));
        assert.equal((await get(editor, base)).turns.length, 3);
        assert.equal((await usage()).summary.providerCalls, 7);
        assert.equal((await usage()).items[0].stage, 'QUERY_REWRITE');
        assert.equal((await usage()).items[0].state, 'FAILED');
      } finally {
        heldRewrite.destroy();
        waitForSourceChange = false;
      }
      passed('改写调用期间前问来源进入回收站，立即终止本轮，无后续生成或新回答记录');
    }
    unsupportedRewrite = false;
    const cases = await (await change(editor, 'post', '/api/conversations/scoped', {
      libraryIds: [], title: '合同与问候验证',
    })).json();
    const give = async (version, input) => {
      const r = await change(editor, 'post', `/api/conversations/${cases.id}/turns`, {
        version, question: input, requestId: randomUUID(),
      });
      return (await r.json()).turns.at(-1);
    };
    const beforeGreeting = (await usage()).summary.providerCalls;
    const greeting = await give(0, '你好');
    assert.equal(greeting.strategy, 'knowledge-greeting-v1');
    assert.match(greeting.answer, /你好.*知识助手/);
    assert.equal((await usage()).summary.providerCalls, beforeGreeting);
    const linked = await give(1, contractQuestion);
    assert.equal(linked.evidence[0].documentId, contract);
    if (linked.strategy !== 'assistant-find-document-v1') assert.match(linked.answer, /合同/);
    const expectedContractCalls = !fixture && linked.strategy === 'assistant-find-document-v1' ? 1 : 2;
    assert.equal((await usage()).summary.providerCalls, beforeGreeting + expectedContractCalls);
    const missing = await give(2, '公司有海底火山探险协议吗');
    assert.match(missing.answer, /^没有找到能回答这个问题的资料/);
    assert.deepEqual(missing.evidence, []);
    assert.equal((await usage()).summary.providerCalls, beforeGreeting + expectedContractCalls + 1);
    passed('问候不外发，无前问的合同提问直接找到原文，缺资料时仅调用理解且无虚构来源');
    report('natural-question-' + suffix, { schemaVersion: '73', externalProvider: !fixture, formalAcceptance: false });
  } finally {
    if (server) await new Promise(resolve => server.close(resolve));
  }
}

run(main, 'query-rewrite');
