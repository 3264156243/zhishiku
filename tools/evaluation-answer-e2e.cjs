const { randomUUID } = require('crypto');
const { assert, path, root, setup, upload, get, change, openUi, passed, report, run } = require('./governance-e2e-support.cjs');

async function main() {
  const { owner, editor, library } = await setup('answer_review');
  const title = '专项复核费用制度';
  const missing = 'qauniqueunanswered20261116';
  const document = await upload(editor, owner, library, title);
  const version = (await get(owner, `/api/documents/${document}`)).version;
  const sets = `/api/libraries/${library}/evaluation-sets`;
  const set = await (await change(owner, 'post', sets, { name: '人工评分专项' })).json();
  const evaluation = `${sets}/${set.id}`;
  await change(owner, 'put', `${evaluation}/questions/1`, {
    version: 0, question: title, scenario: 'ANSWERABLE', expectedAnswer: '依据审批制度执行。',
    evidence: [{ documentId: document, version }]
  });
  await change(owner, 'put', `${evaluation}/questions/2`, {
    version: 1, question: missing, scenario: 'NO_ANSWER', expectedAnswer: '', evidence: []
  });
  await change(owner, 'post', `${evaluation}/freeze`, { version: 2 });
  const item = await (await change(owner, 'post', `${evaluation}/runs`, { snapshot: 1, requestId: randomUUID() })).json();
  const evaluationRun = `${evaluation}/runs/${item.id}`;
  for (const position of [1, 2]) await change(owner, 'post', `${evaluationRun}/next`, { snapshot: 1, position });
  const answers = `${evaluationRun}/answers`;
  const c = await (await change(owner, 'post', '/api/conversations', { libraryId: library, title: '复核来源会话' })).json();
  const conversation = `/api/conversations/${c.id}`;
  const first = await (await change(owner, 'post', `${conversation}/turns`, {
    version: c.version, requestId: randomUUID(), question: title
  })).json();
  await change(owner, 'post', `${conversation}/turns`, {
    version: first.conversation.version, requestId: randomUUID(), question: missing
  });
  assert.equal(first.turns[0].engine, 'mock-v1');
  assert.equal(first.turns[0].evidence[0].documentId, document);
  assert.equal((await editor.context.get(`${answers}/1?snapshot=1`)).status(), 404);

  const page = await openUi();
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
  await page.locator('.nav-secondary>summary').click();
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '知识质量', exact: true }).click();
  async function select(scope, label, choice) {
    const control = scope.getByRole('combobox', { name: label, exact: true });
    await control.focus();
    await control.press('ArrowDown');
    await page.locator('.ant-select-dropdown:visible').getByText(choice, { exact: typeof choice === 'string' }).click();
  }
  await select(page, '选择评测集', '人工评分专项');
  await select(page, '评测集版本', '冻结版 V1');
  await page.getByText('检索评测', { exact: true }).click();
  await page.getByText('生成答案复核', { exact: true }).click();
  async function attach(position) {
    await page.getByRole('button', { name: `复核第 ${position} 题`, exact: true }).click();
    const drawer = page.getByRole('dialog', { name: `复核第 ${position} 题`, exact: true });
    await select(drawer, '待关联的答案', /复核来源会话/);
    await drawer.getByRole('button', { name: '确认关联', exact: true }).click();
    await drawer.getByRole('button', { name: '填写评分', exact: true }).waitFor();
    return drawer;
  }
  let drawer = await attach(1);
  await drawer.getByText('可接受答案与标准证据', { exact: true }).click();
  await drawer.getByText('依据审批制度执行。', { exact: true }).waitFor();
  await drawer.getByText(/模拟模型/).waitFor();
  await drawer.getByRole('button', { name: '填写评分', exact: true }).click();
  await select(drawer, '引用 1 准确性', '准确');
  await select(drawer, '答案正确性', '部分正确');
  await select(drawer, '依据充分性', '充分');
  await drawer.getByLabel('复核备注', { exact: true }).fill('人工复核备注');
  await drawer.getByRole('button', { name: '保存人工评分', exact: true }).click();
  await drawer.getByRole('button', { name: '修改评分', exact: true }).waitFor();
  await page.screenshot({ path: path.join(root, 'docs/evidence/evaluation-answer-desktop.png'), animations: 'disabled' });
  await page.keyboard.press('Escape');
  await drawer.waitFor({ state: 'hidden' });
  passed('网页关联本人同库同题的模拟答案，核对原引用版本并保存人工评分');

  drawer = await attach(2);
  await drawer.getByText(/未调用模型/).waitFor();
  await page.setViewportSize({ width: 390, height: 844 });
  await drawer.getByRole('button', { name: '填写评分', exact: true }).click();
  await select(drawer, '拒答结果', '拒答正确');
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, 'docs/evidence/evaluation-answer-mobile.png'), animations: 'disabled' });
  await drawer.getByRole('button', { name: '保存人工评分', exact: true }).click();
  await drawer.getByRole('button', { name: '修改评分', exact: true }).waitFor();
  const summary = await get(owner, `${answers}?snapshot=1`);
  assert.deepEqual(summary.correctAnswers, { numerator: 0, denominator: 1 });
  assert.deepEqual(summary.sufficientGrounding, { numerator: 1, denominator: 1 });
  assert.deepEqual(summary.accurateCitations, { numerator: 1, denominator: 1 });
  assert.deepEqual(summary.correctRefusals, { numerator: 1, denominator: 1 });
  passed('无答案题独立评分，四类指标可复算，390px 无横向溢出');

  await change(owner, 'delete', conversation);
  await drawer.getByText('原回答或引用不可用', { exact: true }).waitFor({ timeout: 15000 });
  const hidden = await get(owner, `${answers}/1?snapshot=1`);
  assert.equal(hidden.turn, null);
  assert.equal(hidden.review, null);
  assert.deepEqual((await get(owner, `${answers}?snapshot=1`)).accurateCitations, { numerator: 0, denominator: 0 });
  assert.deepEqual(errors, []);
  passed('删除原会话后关闭原答案和评分，撤除相应统计且冻结评测记录仍可查');
  report('evaluation-answer');
}

run(main, 'evaluation-answer');
