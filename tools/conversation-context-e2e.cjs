const { assert, password, setup, get, change, openUi, until, passed, report, run, fs, path, root } =
  require('./governance-e2e-support.cjs');

const caseNumber = Number(process.env.CONTEXT_ACCEPTANCE_CASE);
assert.ok([1, 2, 3].includes(caseNumber), 'Select one isolated case per fresh fixture run.');

async function main() {
  const { owner, editor, editorId, editorName, library } = await setup('conversation_context');
  assert.equal(library, Number(fs.readFileSync(path.join(root, '.local/e2e-answer-library-id'), 'ascii')));
  const secondary = (await (await change(owner, 'post', '/api/libraries', { name: '另一业务范围', description: '合成验收资料' })).json()).id;
  await change(owner, 'put', '/api/libraries/' + secondary + '/members', { userId: editorId, role: 'EDITOR' });
  async function useReaderPermissions() {
    for (const target of [library, secondary])
      await change(owner, 'put', '/api/libraries/' + target + '/members', { userId: editorId, role: 'READER' });
  }
  async function publish(target, title, text) {
    const uploaded = await editor.context.post('/api/libraries/' + target + '/documents', {
      headers: editor.headers,
      multipart: { file: { name: title + '.txt', mimeType: 'text/plain', buffer: Buffer.from(text) } },
    });
    assert.equal(uploaded.status(), 200);
    const document = (await uploaded.json()).id;
    await change(editor, 'post', '/api/documents/' + document + '/transition', { version: 0, action: 'submit' });
    await change(owner, 'post', '/api/documents/' + document + '/transition', { version: 1, action: 'approve' });
    return document;
  }
  const create = async (target, title) => (await (await change(editor, 'post', '/api/conversations/scoped', { libraryIds: [target], title })).json()).id;
  async function send(conversation, question) {
    const version = (await get(editor, '/api/conversations/' + conversation)).conversation.version;
    return (await (await change(editor, 'post', '/api/conversations/' + conversation + '/turns',
      { version, requestId: crypto.randomUUID(), question })).json()).turns.at(-1);
  }
  if (caseNumber === 3) {
    const base = '/api/admin/model-configuration';
    const current = await get(owner, base);
    const saved = await (await change(owner, 'put', base, {
      version: current.version,
      parameters: { topK: 3, searchMode: 'fulltext', temperature: 0, contextBudget: 2048 },
      changeNote: '隔离长对话窗口验收',
    })).json();
    await change(owner, 'post', base + '/publish', { version: saved.version });
    const question = '差旅 ' + '资料 '.repeat(83).trim();
    assert.ok([...question].length <= 256);
    const doc = await publish(secondary, '长对话合成资料', question + '。这是窗口长度验收资料。');
    const shanghai = await publish(library, '上海住宿前置资料', '虚构验收制度。上海出差住宿报销上限为每晚417元。');
    await change(owner, 'post', '/api/admin/embedding-index/documents/' + shanghai);
    await useReaderPermissions();
    const priorConversation = await create(library, '长对话前的上海问题');
    const prior = await send(priorConversation, '上海出差住宿一晚可以报销多少？');
    assert.ok(prior.answer.includes('417'));
    await change(owner, 'delete', '/api/libraries/' + library + '/members/' + editorId);
    const conversation = await create(secondary, '长对话上下文验收');
    let last;
    for (let index = 0; index < 9; index++) last = await send(conversation, question);
    assert.equal(last.context.retainedTurns, 1);
    assert.equal(last.context.omittedTurns, 7);
    assert.equal(last.evidence.length, 1);
    assert.equal(last.evidence[0].documentId, doc);
    assert.ok(JSON.stringify(Array(8).fill(question)).length + JSON.stringify(last.evidence).length > 2048);
    const page = await openUi(editorName, password);
    await page.getByRole('button', { name: '知识问答', exact: true }).click();
    await page.getByRole('button', { name: '长对话上下文验收', exact: true }).click();
    await page.getByText('本轮保留 1 轮问题作为上下文，7 轮较早或不可用内容未纳入。', { exact: true }).waitFor();
    await page.screenshot({ path: path.join(root, 'docs/evidence/conversation-context-window.png'), animations: 'disabled' });
    passed('TC-037-03 2048 字符预算下裁剪近期问题窗口，页面显示省略提示，历史内容未成为新引用');
    report('conversation-context-3', { cases: ['TC-037-03'], model: last.engine, context: last.context, snapshot: 'fresh isolated fixture run' });
    return;
  }

  const shanghai = await publish(library, '上海出差住宿标准', '虚构验收制度。上海出差住宿报销上限为每晚417元。其他城市标准请核对对应资料。');
  const beijing = await publish(library, '北京出差住宿标准', '虚构验收制度。北京出差住宿报销上限为每晚619元。其他城市标准请核对对应资料。');
  await change(owner, 'post', '/api/admin/embedding-index/documents/' + shanghai);
  await change(owner, 'post', '/api/admin/embedding-index/documents/' + beijing);
  await useReaderPermissions();
  const conversation = await create(library, '住宿连续追问');
  const first = await send(conversation, '上海出差住宿一晚可以报销多少？');
  assert.ok(first.answer.includes('417'));
  assert.equal(first.context.retainedTurns, 0);
  assert.notEqual(first.engine, 'mock-v1');

  if (caseNumber === 1) {
    const followUp = await send(conversation, '那北京呢？');
    assert.ok(followUp.answer.includes('619'), 'follow-up should answer Beijing accommodation amount');
    assert.equal(followUp.context.retainedTurns, 1);
    assert.ok(followUp.evidence.some(source => source.documentId === beijing));
    const page = await openUi(editorName, password);
    await page.getByRole('button', { name: '知识问答', exact: true }).click();
    await page.getByRole('button', { name: '住宿连续追问', exact: true }).click();
    await page.getByRole('heading', { name: '那北京呢？', exact: true }).waitFor();
    await page.getByRole('button', { name: '检索信息', exact: true }).last().click();
    await page.getByText('保留 1 轮前问，省略 0 轮', { exact: true }).waitFor();
    await page.keyboard.press('Escape');
    await page.getByRole('region', { name: '对话消息' }).getByRole('button', { name: '北京出差住宿标准', exact: true }).last().click();
    const reader = page.getByRole('dialog', { name: '引用原文', exact: true });
    await reader.locator('[data-citation-highlight]').waitFor();
    await page.screenshot({ path: path.join(root, 'docs/evidence/conversation-context-followup.png'), animations: 'disabled' });
    passed('TC-037-01 真实语言及向量模型结合前问理解北京住宿追问，引用北京标准并定位原文');
    report('conversation-context-1', { cases: ['TC-037-01'], engine: followUp.engine, context: followUp.context, snapshot: 'fresh isolated fixture run' });
    return;
  }

  const other = await create(secondary, '不同范围的追问');
  const outside = await send(other, '上海住宿金额是多少？');
  assert.equal(outside.context.retainedTurns, 0);
  assert.equal(outside.evidence.length, 0);
  assert.ok(!outside.answer.includes('417'));
  await change(owner, 'delete', '/api/libraries/' + library + '/members/' + editorId);
  const hidden = await editor.context.get('/api/conversations/' + conversation);
  assert.equal(hidden.status(), 404);
  assert.ok(!(await hidden.text()).includes('417'));
  const rejected = await editor.context.post('/api/conversations/' + conversation + '/turns',
    { headers: editor.headers, data: { version: 1, requestId: crypto.randomUUID(), question: '上海金额是多少？' } });
  assert.equal(rejected.status(), 404);
  assert.ok(!(await rejected.text()).includes('417'));
  const page = await openUi(editorName, password);
  await page.getByRole('button', { name: '知识问答', exact: true }).click();
  await page.getByRole('button', { name: '不同范围的追问', exact: true }).click();
  assert.equal(await page.getByRole('button', { name: '上海出差住宿标准', exact: true }).count(), 0);
  assert.equal(await page.getByText(/417/).count(), 0);
  passed('TC-037-02 切到另一库的会话不复用前问及来源，原库撤权后禁止继续生成并隐藏旧来源');
  report('conversation-context-2', { cases: ['TC-037-02'], snapshot: 'fresh isolated fixture run' });
}

run(main, 'conversation-context-' + caseNumber);
