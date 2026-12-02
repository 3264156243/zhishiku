const { randomUUID } = require('node:crypto');
const { assert, password, setup, get, change, openUi, passed, report, run } = require('./governance-e2e-support.cjs');

const question = '出差住酒店一晚能报多少？';
const policy = '虚构测试制度：本试用案例的差旅住宿费用报销限额为每晚 380 元。';
const unrelated = '虚构测试制度：员工应按季度更换公司账号密码。';

async function main() {
  const { owner, editor, editorId, editorName, library } = await setup('embedding');
  async function addLibrary(name) {
    const row = await (await change(owner, 'post', '/api/libraries', { name, description: '合成试验' })).json();
    await change(owner, 'put', `/api/libraries/${row.id}/members`, { userId: editorId, role: 'EDITOR', canDownload: true });
    return row.id;
  }
  const secondaryName = '跨库语义试用库';
  const secondary = await addLibrary(secondaryName);
  const status = await get(owner, '/api/admin/embedding-index');
  assert.equal(status.configured, true);
  assert.deepEqual(status.testLibraries.map(item => item.id).sort((a, b) => a - b), [library, secondary]);
  const libraryName = status.testLibraries.find(item => item.id === library).name;
  assert.equal(status.model, 'BAAI/bge-m3');
  async function publish(name, text, targetLibrary = library) {
    const uploaded = await editor.context.post(`/api/libraries/${targetLibrary}/documents`, {
      headers: editor.headers,
      multipart: { file: { name: name + '.txt', mimeType: 'text/plain', buffer: Buffer.from(text) } },
    });
    assert.equal(uploaded.status(), 200);
    const document = (await uploaded.json()).id;
    await change(editor, 'post', `/api/documents/${document}/transition`, { version: 0, action: 'submit' });
    await change(owner, 'post', `/api/documents/${document}/transition`, { version: 1, action: 'approve' });
    return document;
  }
  const target = await publish('测试附件甲', policy);
  const noise = await publish('测试附件乙', unrelated);
  const parallelEvidence = await publish('跨库附件', policy.replace('380', '520'), secondary);
  const page = await openUi();
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
  await page.locator('.nav-secondary>summary').click();
  await page.getByRole('button', { name: '检索与模型配置', exact: true }).click();
  await page.getByRole('button', { name: '向量检索试用', exact: true }).click();
  const drawer = page.getByRole('dialog', { name: '向量检索试用' });
  await drawer.getByText('BAAI/bge-m3', { exact: true }).waitFor();
  await drawer.getByRole('combobox', { name: '选择试用知识库', exact: true }).click();
  await page.locator('.ant-select-dropdown:visible').getByText(libraryName, { exact: true }).click();
  await drawer.getByRole('combobox', { name: '选择测试资料' }).click();
  await page.getByText('测试附件甲', { exact: true }).last().click();
  await drawer.getByRole('button', { name: '建立索引' }).click();
  const indexed = page.waitForResponse(response => response.url().endsWith(`/api/admin/embedding-index/documents/${target}`) && response.request().method() === 'POST');
  await page.getByRole('dialog', { name: '建立索引？' }).getByRole('button', { name: '建立索引', exact: true }).click();
  assert.equal((await indexed).status(), 200);
  await change(owner, 'post', `/api/admin/embedding-index/documents/${noise}`);
  await change(owner, 'post', `/api/admin/embedding-index/documents/${parallelEvidence}`);
  const denied = await editor.context.post(`/api/admin/embedding-index/documents/${target}`, { headers: editor.headers });
  assert.equal(denied.status(), 403);
  passed('管理员通过页面为合成资料建立真实向量索引，普通成员被拒绝');

  async function ask(libraryIds) {
    const session = await (await change(editor, 'post', '/api/conversations/scoped', { libraryIds, title: '语义问答试验' })).json();
    const detail = await (await change(editor, 'post', `/api/conversations/${session.id}/turns`, {
      version: session.version, requestId: randomUUID(), question,
    })).json();
    return { session, turn: detail.turns[0] };
  }
  const combined = (await ask([])).turn;
  assert.equal(combined.strategy, 'authorized-hybrid-v1');
  assert.deepEqual(combined.answerScope.matches.map(item => item.documentId).sort((a, b) => a - b), [target, parallelEvidence]);
  assert.deepEqual(combined.answerScope.modelLibraries, [library]);
  assert.deepEqual(combined.evidence.map(item => item.documentId), [target]);
  passed('全部可读库均获准时可跨库语义查找，生成模型仍只使用独立获准库');
  await addLibrary('不启用语义的日常库');
  const baseline = await ask([]);
  assert.equal(baseline.turn.strategy, 'authorized-keyword-v1');
  assert.equal(baseline.turn.evidence.length, 0);
  const questionPage = await openUi(editorName, password);
  questionPage.on('pageerror', error => errors.push(error.message));
  await questionPage.getByRole('button', { name: '知识问答', exact: true }).click();
  const picker = questionPage.getByRole('combobox', { name: '新会话的知识库', exact: true });
  await picker.click();
  await questionPage.locator('.ant-select-dropdown:visible').getByText(libraryName, { exact: true }).click();
  if (!(await questionPage.locator('.ant-select-dropdown:visible').count())) await picker.click();
  await questionPage.locator('.ant-select-dropdown:visible').getByText(secondaryName, { exact: true }).click();
  await picker.press('Escape');
  await questionPage.getByRole('button', { name: '新建会话', exact: true }).click();
  await questionPage.getByLabel('问题或检索关键词').fill(question);
  const answer = questionPage.waitForResponse(response =>
    /\/api\/conversations\/\d+\/turns$/.test(response.url()) && response.request().method() === 'POST',
    { timeout: 45000 });
  await questionPage.getByRole('button', { name: '发送问题', exact: true }).click();
  const answerResponse = await answer;
  assert.equal(answerResponse.status(), 200);
  const detail = await answerResponse.json();
  const turn = detail.turns[0];
  await questionPage.getByText('检索：关键词与语义', { exact: true }).waitFor();
  assert.equal(turn.strategy, 'authorized-hybrid-v1');
  assert.notEqual(turn.engine, 'mock-v1');
  assert.match(turn.answer, /380/);
  assert.doesNotMatch(turn.answer, /520/);
  assert.deepEqual(turn.answerScope.matches.map(item => item.documentId).sort((a, b) => a - b), [target, parallelEvidence]);
  assert.deepEqual(turn.evidence.map(item => item.documentId), [target]);
  passed('选中试用库后语义找回同义资料，真实语言模型依据资料回答，排除无关资料');

  const citationResponse = questionPage.waitForResponse(response =>
    response.url().endsWith(`/api/conversations/${detail.conversation.id}/turns/${turn.id}/citations/0`));
  await questionPage.getByRole('button', { name: '测试附件甲', exact: true }).click();
  const loaded = await citationResponse;
  assert.equal(loaded.status(), 200);
  const citation = await loaded.json();
  assert.equal(citation.document.id, target);
  assert.equal(citation.document.content.slice(citation.location.start, citation.location.end), policy);
  await questionPage.getByRole('dialog', { name: '引用原文' }).getByText('已定位到正文第1行附近').waitFor();
  assert.deepEqual(errors, []);
  passed('问答引用入口返回原文和实际片段坐标');
  const savedIndex = await get(owner, `/api/admin/embedding-index/documents/${target}`);
  assert.equal(savedIndex.state, 'READY');
  assert.match(savedIndex.buildId, /^[0-9a-f-]{36}$/);
  await drawer.getByText('索引已就绪', { exact: true }).waitFor();
  await drawer.getByRole('button', { name: '移除向量索引', exact: true }).click();
  const confirmation = page.getByRole('dialog', { name: '移除向量索引？' });
  const deletion = page.waitForResponse(response =>
    response.url().endsWith(`/api/admin/embedding-index/documents/${target}`) && response.request().method() === 'DELETE');
  await confirmation.getByRole('button', { name: '移除向量索引', exact: true }).click();
  assert.equal((await deletion).status(), 204);
  await drawer.getByText('未建立索引', { exact: true }).waitFor();
  const removed = await ask([library]);
  assert.equal(removed.turn.strategy, 'authorized-keyword-v1');
  assert.ok(removed.turn.evidence.every(item => item.documentId !== target));
  assert.equal((await get(editor, `/api/documents/${target}`)).content, policy);
  passed('管理员移除向量索引后页面刷新，语义问答停止引用该资料且原文仍可读取');
  report('embedding-hybrid', { browser: 'Microsoft Edge', embedding: status.model, answerModel: turn.engine });
}

run(main, 'embedding-hybrid');