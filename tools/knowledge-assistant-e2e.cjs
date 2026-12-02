const https = require('node:https');
const { randomUUID } = require('node:crypto');
const { fs, path, root, assert, password, setup, change, get, openUi, passed, report, run } =
  require('./governance-e2e-support.cjs');

const titles = {
  travel: '轨道交通凭证',
  lodging: '住宿额度',
  contract: '入职合同模板',
  restricted: '未授权奖金底稿',
};
const questions = {
  compound: '出门办事，坐车和住店的钱分别怎么处理？',
  followUp: '那一晚最多能用多少？',
  file: '合同模板在哪？',
  clarify: '我想办手续',
  clarifyReply: '入职那种',
  missing: '月球采样工具能报销吗？',
  unrelated: '讲一段太空笑话',
  assistance: '你能帮我做什么？',
  mixed: '有哪两条资料可以参考？',
  alternate: '外出公干，车票的费用和旅馆花销各按什么标准核销？',
  liveClarify: '我想了解公司的手续，应该怎么做？',
  summary: '能把新同事要签的协议主要写了什么讲一下吗？',
  namedSummary: '入职合同的主要条款',
  general: '扫描件的 OCR 为什么会认错字？',
  generalMention: 'Java 有哪些主要特性？',
  generalGrounded: '什么是电子发票？',
  missedFollowUp: '是说住宿那一项',
};
const clarification = '你想了解入职手续，还是离职手续？';
const restrictedMarker = 'SYNTHETIC-UNREADABLE-7618';
const providerCalls = [];
const providerFailures = [];
const planner = (intent, queries = [], question = null) => ({ intent, queries, clarification: question });

function planFor(input) {
  assert.deepEqual(Object.keys(input).sort(), ['priorQuestions', 'question']);
  assert.ok(Array.isArray(input.priorQuestions));
  switch (input.question) {
    case questions.compound: return planner('ANSWER', ['出差交通费报销', '出差住宿费报销']);
    case questions.followUp:
      assert.ok(input.priorQuestions.includes(questions.compound), 'follow-up preserves the grounded prior question');
      return planner('ANSWER', [titles.lodging]);
    case questions.file: return planner('FIND_DOCUMENT', [titles.contract]);
    case questions.clarify: return planner('CLARIFY', [], clarification);
    case questions.clarifyReply:
      assert.ok(input.priorQuestions.includes(questions.clarify), 'clarification reply keeps the initiating user question');
      assert.ok(!input.priorQuestions.includes(clarification), 'assistant-generated words cannot become trusted planner context');
      return planner('FIND_DOCUMENT', [titles.contract]);
    case questions.missing: return planner('ANSWER', ['月球采样工具', '环月特殊物资']);
    case questions.missedFollowUp:
      assert.equal(input.priorQuestions.at(-1), questions.missing);
      return planner('ANSWER', [titles.lodging]);
    case questions.summary: return planner('SUMMARIZE_DOCUMENT', ['新员工入职合同模板', '员工劳动合同']);
    case questions.namedSummary: return planner('GENERAL_KNOWLEDGE', ['入职合同']);
    case questions.general: return planner('GENERAL_KNOWLEDGE', ['OCR']);
    case questions.generalMention: return planner('GENERAL_KNOWLEDGE', ['Java']);
    case questions.generalGrounded: return planner('GENERAL_KNOWLEDGE', ['电子发票']);
    case questions.unrelated: return planner('OUT_OF_SCOPE');
    case questions.assistance: return planner('ASSISTANCE');
    case questions.mixed: return planner('ANSWER', [titles.travel, titles.restricted]);
    default: assert.fail('Unexpected planner fixture question');
  }
}

function answerFromEvidence(prompt) {
  assert.ok(!prompt.includes(titles.restricted) && !prompt.includes(restrictedMarker),
    'the generation model must not receive unauthorized evidence or a private title');
  const serialized = prompt.match(/本轮编号的授权摘录：\s*(\[[^\r\n]+\])/);
  assert.ok(serialized, 'numbered authorized evidence is passed to the generation model');
  const evidence = JSON.parse(serialized[1]);
  const sources = new Map(evidence.map(item => [item.title, item]));
  if (prompt.includes(questions.generalMention)) {
    assert.ok(evidence.some(item => item.excerpt.includes('Java 21')));
    const version = evidence.find(item => item.excerpt.includes('Java 21'));
    return { status: 'answered', answer: '资料仅提到系统使用 Java 21，未说明该语言的特性。', citations: [version.citation] };
  }
  if (prompt.includes(questions.generalGrounded)) {
    const definition = evidence.find(item => item.excerpt.includes('数字化票据'));
    assert.ok(definition);
    return { status: 'answered', answer: '电子发票是以电子形式开具的数字化票据。', citations: [definition.citation] };
  }
  if (prompt.includes(questions.summary) || prompt.includes(questions.namedSummary)) {
    assert.ok(evidence.length >= 3);
    assert.ok(evidence.every(item => item.title === titles.contract));
    const first = evidence.find(item => item.excerpt.includes('弹性工时'));
    const last = evidence.find(item => item.excerpt.includes('按月结算'));
    assert.ok(first && last && first.citation !== last.citation);
    return { status: 'answered', answer: '合同包括弹性工时和按月结算的约定。', citations: [first.citation, last.citation] };
  }
  if (prompt.includes(questions.mixed)) {
    assert.deepEqual([...sources.keys()], [titles.travel]);
    return { status: 'answered', answer: '可参考轨道交通凭证规则，需保留电子发票。', citations: [sources.get(titles.travel).citation] };
  }
  if (prompt.includes(questions.followUp) || prompt.includes(questions.missedFollowUp)) {
    assert.ok(sources.get(titles.lodging).excerpt.includes('520'));
    return { status: 'answered', answer: '住宿每晚最高可报销 520 元。', citations: [sources.get(titles.lodging).citation] };
  }
  assert.ok(prompt.includes(questions.compound));
  assert.ok(sources.get(titles.travel).excerpt.includes('电子发票'));
  assert.ok(sources.get(titles.lodging).excerpt.includes('520'));
  return {
    status: 'answered',
    answer: '交通费要附电子发票。住宿每晚最高可报销 520 元。',
    citations: [sources.get(titles.travel).citation, sources.get(titles.lodging).citation],
  };
}

async function startProvider() {
  assert.ok(process.env.ZHIXU_TEST_PROVIDER_PFX, 'Run through the isolated TLS fixture runner');
  const server = https.createServer({
    pfx: fs.readFileSync(process.env.ZHIXU_TEST_PROVIDER_PFX), passphrase: 'fixture-only',
  }, async (request, response) => {
    if (request.url !== '/v1/chat/completions' || request.headers.authorization !== 'Bearer fixture-only') {
      response.writeHead(400).end();
      return;
    }
    try {
      const body = [];
      for await (const chunk of request) body.push(chunk);
      const input = JSON.parse(Buffer.concat(body).toString('utf8'));
      const isPlan = input.messages[0].content.includes('企业知识库助手的意图规划器');
      const prompt = input.messages[1].content;
      const isGeneral = input.messages[0].content.includes('本轮没有企业资料');
      let data;
      if (isGeneral) {
        const { question } = JSON.parse(prompt);
        assert.ok([questions.general, questions.generalMention].includes(question));
        assert.deepEqual(JSON.parse(prompt), { question });
        data = { status: 'answered', answer: question === questions.general
          ? 'OCR 识别受清晰度、字体和版面影响。' : 'Java 支持面向对象、垃圾回收和跨平台运行。', citations: [] };
      } else data = isPlan ? planFor(JSON.parse(prompt)) : answerFromEvidence(prompt);
      providerCalls.push(isPlan ? 'QUERY_REWRITE' : 'GENERATION');
      const id = 'assistant-fixture-' + randomUUID();
      const model = 'fixture-model';
      const usage = { prompt_tokens: 51, completion_tokens: 12 };
      const content = JSON.stringify(data);
      if (input.stream) {
        const events = [
          JSON.stringify({ id, model, choices: [{ index: 0, delta: { content }, finish_reason: 'stop' }] }),
          JSON.stringify({ id, model, choices: [], usage }),
          '[DONE]',
        ];
        response.writeHead(200, { 'Content-Type': 'text/event-stream' });
        response.end(events.map(event => 'data: ' + event + '\n\n').join(''));
      } else {
        response.writeHead(200, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify({ id, model, usage, choices: [{ finish_reason: 'stop', message: { content } }] }));
      }
    } catch (error) {
      providerFailures.push(error.message);
      response.writeHead(422).end('Fixture request did not meet the expected contract');
    }
  });
  await new Promise((resolve, reject) => server.once('error', reject).listen(8848, '127.0.0.1', resolve));
  return server;
}

async function main() {
  const live = process.env.ZHIXU_ASSISTANT_LIVE === '1';
  const server = live ? null : await startProvider();
  try {
    const { owner, editor, editorId, editorName, library } = await setup('assistant');
    assert.equal(library, Number(fs.readFileSync(path.join(root, '.local/e2e-answer-library-id'), 'ascii')));
    async function publish(libraryId, title, text) {
      const response = await editor.context.post(`/api/libraries/${libraryId}/documents`, {
        headers: editor.headers, multipart: {
          file: { name: title + '.txt', mimeType: 'text/plain', buffer: Buffer.from(text) },
        },
      });
      assert.equal(response.status(), 200);
      const { id } = await response.json();
      await change(editor, 'post', `/api/documents/${id}/transition`, { version: 0, action: 'submit' });
      await change(owner, 'post', `/api/documents/${id}/transition`, { version: 1, action: 'approve' });
      return id;
    }
    const travel = await publish(library, titles.travel, '轨道交通凭证制度：差旅交通费报销时，交通费用须提供电子发票。电子发票是以电子形式开具的数字化票据。');
    const lodging = await publish(library, titles.lodging, '住宿额度制度：差旅住宿费报销时，每晚最高可报销 520 元。');
    const contract = await publish(library, titles.contract,
      '入职合同模板：新员工入职使用的测试合同。\n\n# 工时\n本合同约定弹性工时。\n\n# 保障\n'
      + '合成资料供问答验证。'.repeat(28) + '\n\n# 报酬\n约定按月结算。');
    if (!live) await publish(library, '运行环境', '项目目前使用 Java 21。');
    if (live) {
      const embedding = await get(owner, '/api/admin/embedding-index');
      assert.equal(embedding.configured, true);
      assert.equal(embedding.model, 'BAAI/bge-m3');
      assert.deepEqual(embedding.testLibraries.map(item => item.id), [library]);
      for (const id of [travel, lodging, contract]) {
        const index = `/api/admin/embedding-index/documents/${id}`;
        await change(owner, 'post', index);
        const status = await get(owner, index);
        assert.equal(status.state, 'READY');
        assert.match(status.buildId, /^[0-9a-f-]{36}$/);
      }
      passed('真实向量模型只索引三个隔离合成样本，不接触业务资料');
    } else {
      const privateLibrary = await (await change(owner, 'post', '/api/libraries', {
        name: '不可访问的合成资料库', description: '权限验证',
      })).json();
      await change(owner, 'put', `/api/libraries/${privateLibrary.id}/members`, {
        userId: editorId, role: 'EDITOR', canDownload: false,
      });
      const restricted = await publish(privateLibrary.id, titles.restricted, `${titles.restricted} ${restrictedMarker}`);
      await change(owner, 'delete', `/api/libraries/${privateLibrary.id}/members/${editorId}`);
      assert.equal((await editor.context.get(`/api/documents/${restricted}`)).status(), 404);
    }

    const create = async title => (await (await change(editor, 'post', '/api/conversations/scoped', {
      libraryIds: [library], title,
    })).json()).id;
    const session = await create('员工知识助手验证');
    const clarificationSession = await create('助手澄清验证');
    const page = await openUi(editorName, password);
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.getByRole('button', { name: '知识问答', exact: true }).click();
    await page.getByRole('button', { name: '员工知识助手验证', exact: true }).click();
    const body = value => page.locator('.conversation-turn').filter({
      has: page.getByRole('heading', { name: value, exact: true }),
    });
    async function askUi(input) {
      await page.getByRole('textbox', { name: /问题/ }).fill(input);
      await page.getByRole('button', { name: '发送问题' }).click();
      const turn = body(input);
      await turn.getByLabel('回答正文', { exact: true }).waitFor({ timeout: 30000 });
      return turn;
    }
    async function askApi(conversation, version, input) {
      const result = await change(editor, 'post', `/api/conversations/${conversation}/turns`, {
        requestId: randomUUID(), version, question: input,
      });
      return (await result.json()).turns.at(-1);
    }
    async function latest(conversation) {
      return (await get(editor, `/api/conversations/${conversation}`)).turns.at(-1);
    }
    async function openSource(turn, title) {
      const reader = page.getByRole('dialog', { name: '引用原文', exact: true });
      await turn.getByRole('button', { name: title, exact: true }).click();
      await reader.getByRole('heading', { name: title, exact: true }).waitFor();
      await reader.locator('.ant-drawer-close').click();
      await reader.waitFor({ state: 'hidden' });
    }
    const now = Date.now();
    const usageFilter = new URLSearchParams({
      from: new Date(now - 3600000).toISOString(), until: new Date(now + 60000).toISOString(),
      userId: String(editorId), size: '50',
    });
    const usage = () => get(owner, '/api/admin/model-usage?' + usageFilter);

    if (live) {
      function verifyGrounding(turn) {
        assert.match(turn.answer, /电子发票/);
        assert.match(turn.answer, /520/);
        assert.deepEqual(new Set(turn.evidence.map(item => item.documentId)), new Set([travel, lodging]));
      }
      const synthesis = await askUi(questions.compound);
      verifyGrounding(await latest(session));
      await openSource(synthesis, titles.travel);
      await openSource(synthesis, titles.lodging);
      const alternate = await create('自然语句改写验证');
      verifyGrounding(await askApi(alternate, 0, questions.alternate));
      passed('真实模型理解两种自然说法，综合两份合成制度并给出可打开的原文');

      const file = await askUi(questions.file);
      const located = await latest(session);
      assert.equal(located.strategy, 'assistant-find-document-v1');
      assert.deepEqual(located.evidence.map(item => item.documentId), [contract]);
      await openSource(file, titles.contract);
      passed('真实模型识别找文件的意图，提供可打开的合同原件');

      const clarified = await askApi(clarificationSession, 0, questions.liveClarify);
      assert.equal(clarified.strategy, 'assistant-clarify-v1');
      assert.match(clarified.answer, /[？?]\s*$/);
      assert.deepEqual(clarified.evidence, []);
      passed('真实模型识别手续问题有歧义，只提出澄清问题');

      const ledger = await usage();
      const expected = ['QUERY_REWRITE', 'GENERATION', 'QUERY_REWRITE', 'GENERATION', 'QUERY_REWRITE', 'QUERY_REWRITE'];
      assert.equal(ledger.summary.providerCalls, expected.length);
      assert.equal(ledger.summary.reportedCalls, expected.length);
      assert.ok(ledger.items.every(item => item.state === 'SUCCEEDED'));
      assert.deepEqual(ledger.items.map(item => item.stage).reverse(), expected);
      assert.deepEqual(errors, []);
      passed('真实模型规划和生成均保存回执，找文件和澄清只调用规划');
      report('knowledge-assistant-live', { externalProvider: true, embeddingModel: 'BAAI/bge-m3', formalAcceptance: false });
      return;
    }

    const synthesis = await askUi(questions.compound);
    await synthesis.getByLabel('回答正文').getByText(/电子发票.*520/).waitFor();
    const answer = await latest(session);
    assert.equal(answer.strategy, 'assistant-multi-query-v1');
    assert.deepEqual(new Set(answer.evidence.map(item => item.documentId)), new Set([travel, lodging]));
    await openSource(synthesis, titles.travel);
    await openSource(synthesis, titles.lodging);
    assert.equal(await synthesis.getByRole('list', { name: '资料摘录' }).count(), 0);
    assert.deepEqual(providerCalls, ['QUERY_REWRITE', 'GENERATION']);
    passed('复合问题拆成两个查询，模型综合两份授权制度，回答可打开两处原文');

    const following = await askApi(session, 1, questions.followUp);
    assert.match(following.answer, /520/);
    assert.deepEqual(following.evidence.map(item => item.documentId), [lodging]);
    assert.deepEqual(providerCalls.slice(2), ['QUERY_REWRITE', 'GENERATION']);
    passed('含糊的追问沿用有依据的前文，查找正确的制度并实际生成回答');

    // Resynchronize the browser's conversation version after the direct API turn.
    await body(questions.followUp).getByLabel('回答正文', { exact: true }).waitFor();
    const file = await askUi(questions.file);
    const located = await latest(session);
    assert.equal(located.strategy, 'assistant-find-document-v1');
    assert.deepEqual(located.evidence.map(item => item.documentId), [contract]);
    await openSource(file, titles.contract);
    assert.deepEqual(providerCalls.slice(4), ['QUERY_REWRITE']);
    passed('找文件意图直接提供原件入口，没有发起第二次模型生成');

    await page.getByRole('button', { name: '助手澄清验证', exact: true }).click();
    const clarifying = await askUi(questions.clarify);
    const clarified = await latest(clarificationSession);
    assert.equal(clarified.strategy, 'assistant-clarify-v1');
    assert.match(clarified.answer, /入职.*离职.*[？?]/);
    assert.deepEqual(clarified.evidence, []);
    assert.equal(await clarifying.locator('.conversation-turn-tools').count(), 0);
    const resolved = await askApi(clarificationSession, 1, questions.clarifyReply);
    assert.equal(resolved.strategy, 'assistant-find-document-v1');
    assert.deepEqual(resolved.evidence.map(item => item.documentId), [contract]);
    assert.deepEqual(providerCalls.slice(5), ['QUERY_REWRITE', 'QUERY_REWRITE']);
    passed('先澄清手续种类，再结合此前用户问题正确找到入职合同，澄清过程不检索或伪造引用');

    const missed = await askApi(clarificationSession, 2, questions.missing);
    assert.match(missed.answer, /没有找到|无法确认|资料不足/);
    assert.deepEqual(missed.evidence, []);
    const unrelated = await askApi(clarificationSession, 3, questions.unrelated);
    assert.equal(unrelated.strategy, 'assistant-out-of-scope-v1');
    assert.deepEqual(unrelated.evidence, []);
    const assistance = await askApi(clarificationSession, 4, questions.assistance);
    assert.equal(assistance.strategy, 'assistant-assistance-v1');
    assert.deepEqual(assistance.evidence, []);
    assert.deepEqual(providerCalls.slice(7), ['QUERY_REWRITE', 'QUERY_REWRITE', 'QUERY_REWRITE']);
    passed('找不到依据、超出范围和询问能力均由对应流程处理，不生成无依据业务回答');

    const mixed = await askApi(clarificationSession, 5, questions.mixed);
    assert.deepEqual(mixed.evidence.map(item => item.documentId), [travel]);
    assert.ok(!JSON.stringify(mixed).includes(titles.restricted));
    assert.deepEqual(providerCalls.slice(10), ['QUERY_REWRITE', 'GENERATION']);
    passed('模型计划包含未授权资料名称时，私有库内容既不进入生成请求，也不出现在答案和引用中');

    const contextSession = await create('未命中追问验证');
    assert.deepEqual((await askApi(contextSession, 0, questions.missing)).evidence, []);
    const retryContext = await askApi(contextSession, 1, questions.missedFollowUp);
    assert.match(retryContext.answer, /520/);
    assert.deepEqual(retryContext.evidence.map(source => source.documentId), [lodging]);
    const summary = await askApi(contextSession, 2, questions.summary);
    assert.match(summary.answer, /弹性工时.*按月结算/);
    assert.equal(summary.evidence.length, 2);
    assert.ok(summary.evidence.every(source => source.documentId === contract && source.location));
    const named = await askApi(contextSession, 3, questions.namedSummary);
    assert.equal(named.strategy, 'assistant-summary-v1');
    assert.equal(named.evidence.length, 2);
    await body(questions.mixed).getByLabel('回答正文', { exact: true }).waitFor({ timeout: 20000 });
    let callOffset = providerCalls.length;
    const general = await askUi(questions.general);
    await general.getByText('AI 通用知识', { exact: true }).waitFor();
    assert.equal(await general.getByRole('list', { name: '原文来源' }).count(), 0);
    assert.equal((await latest(clarificationSession)).prompt.source, 'GENERAL');
    assert.deepEqual(providerCalls.slice(callOffset), ['QUERY_REWRITE', 'GENERATION']);
    passed('未命中可继续追问，文档总结引用多个章节，零命中通用知识不传公司资料');

    callOffset = providerCalls.length;
    const mention = await askUi(questions.generalMention);
    await mention.getByText('AI 通用知识', { exact: true }).waitFor();
    const fallback = await latest(clarificationSession);
    assert.equal(fallback.prompt.source, 'GENERAL');
    assert.deepEqual(fallback.evidence, []);
    assert.equal(fallback.answerScope, null);
    assert.deepEqual(providerCalls.slice(callOffset), ['QUERY_REWRITE', 'GENERATION', 'GENERATION']);
    callOffset = providerCalls.length;
    const grounded = await askUi(questions.generalGrounded);
    await grounded.getByText('知识库资料', { exact: true }).waitFor();
    await openSource(grounded, titles.travel);
    assert.deepEqual((await latest(clarificationSession)).evidence.map(source => source.documentId), [travel]);
    assert.deepEqual(providerCalls.slice(callOffset), ['QUERY_REWRITE', 'GENERATION']);
    passed('通用问题优先使用资料定义，只有提及关键词而没有答案时才独立回退给 AI');

    const ledger = await usage();
    assert.equal(ledger.summary.providerCalls, providerCalls.length);
    assert.equal(ledger.summary.reportedCalls, providerCalls.length);
    assert.ok(ledger.items.every(item => item.state === 'SUCCEEDED'));
    assert.deepEqual(ledger.items.map(item => item.stage).reverse(), providerCalls);
    assert.deepEqual(providerFailures, []);
    assert.deepEqual(errors, []);
    passed('规划与回答回执分别记账，所有调用可追溯');

    await page.getByRole('button', { name: '员工知识助手验证', exact: true }).click();
    await synthesis.getByLabel('回答正文').waitFor();
    await page.screenshot({ path: path.join(root, 'docs/evidence/knowledge-assistant-desktop.png'), animations: 'disabled' });
    await page.setViewportSize({ width: 390, height: 844 });
    await synthesis.scrollIntoViewIfNeeded();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth + 1), false);
    await page.screenshot({ path: path.join(root, 'docs/evidence/knowledge-assistant-mobile.png'), animations: 'disabled' });
    passed('桌面与移动浏览器展示综合答案和原文入口，移动端没有横向溢出');
    report('knowledge-assistant-fixture', { externalProvider: false, formalAcceptance: false });
  } finally {
    if (providerFailures.length) console.error(providerFailures.join('\n'));
    if (server) {
      server.closeAllConnections();
      await new Promise(resolve => server.close(resolve));
    }
  }
}

run(main, 'knowledge-assistant');
