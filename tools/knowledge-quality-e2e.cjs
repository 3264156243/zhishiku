const { assert, setup, get, change, openUi, upload, until, passed, report, run, path, root } = require('./governance-e2e-support.cjs');
const { randomUUID } = require('crypto');

async function main() {
  const { owner, editor, editorId, library } = await setup('quality');
  const document = await upload(editor, owner, library, '可核验标准证据');
  const base = `/api/libraries/${library}`;
  const input = { requestId: randomUUID(), summary: '需补充报销流程', description: '请补充审批顺序。' };
  const gap = await (await change(editor, 'post', `${base}/knowledge-gaps`, input)).json();
  assert.equal((await (await change(editor, 'post', `${base}/knowledge-gaps`, input)).json()).id, gap.id);
  assert.equal((await editor.context.get(`${base}/knowledge-gaps?inbox=true`)).status(), 404);
  assert.equal((await editor.context.get(`${base}/evaluation-sets`)).status(), 404);
  assert.equal((await get(owner, `${base}/knowledge-gaps?inbox=true`)).items[0].reporterId, undefined);
  passed('主动提交按账号和库去重，普通成员无处理队列及评测权限');

  const page = await openUi();
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
  await page.locator('.nav-secondary>summary').click();
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '知识质量', exact: true }).click();
  async function select(box, label, option) {
    const control = box.getByRole('combobox', { name: label, exact: true });
    await control.focus();
    await control.press('ArrowDown');
    await page.locator('.ant-select-dropdown:visible').getByText(option, { exact: true }).click();
  }
  async function saveDialog(title) {
    const dialog = page.getByRole('dialog', { name: title, exact: true });
    await dialog.getByRole('button', { name: '保存质量记录', exact: true }).click();
    await dialog.waitFor({ state: 'hidden' });
  }
  await page.getByRole('button', { name: '新建评测集', exact: true }).click();
  await page.getByLabel('评测集名称', { exact: true }).fill('费用制度标准评测');
  await saveDialog('新建评测集');
  const set = (await get(owner, `${base}/evaluation-sets`)).items[0];
  const setUrl = `${base}/evaluation-sets/${set.id}`;
  await page.getByRole('button', { name: '添加题目', exact: true }).click();
  await page.getByLabel('问题', { exact: true }).fill('可核验标准证据');
  await saveDialog('标注评测题');
  assert.equal((await get(owner, setUrl)).questions[0].scenario, 'UNLABELED');
  const freeze = (version) => owner.context.post(`${setUrl}/freeze`, { headers: owner.headers, data: { version } });
  assert.equal((await freeze(1)).status(), 409);
  await page.getByRole('button', { name: '编辑题目', exact: true }).click();
  const question = page.getByRole('dialog', { name: '标注评测题', exact: true });
  await select(question, '标注场景', '可回答');
  await question.getByLabel('可接受答案', { exact: true }).fill('按资料所列流程先审批。');
  await select(question, '标准证据', '可核验标准证据');
  await question.getByText('标注评测题', { exact: true }).click();
  await saveDialog('标注评测题');
  await change(owner, 'put', `${setUrl}/questions/3`, {
    version: 2, question: 'abcqauniquezeroquery', scenario: 'NO_ANSWER', expectedAnswer: '', evidence: []
  });
  await change(owner, 'put', `${setUrl}/questions/5`, {
    version: 3, question: '只有有权的员工才能查看', scenario: 'DOCUMENT_RESTRICTED', expectedAnswer: '', evidence: []
  });
  await page.getByText('只有有权的员工才能查看', { exact: true }).waitFor();
  await page.getByRole('button', { name: '冻结当前草稿', exact: true }).click();
  await page.getByRole('dialog', { name: '冻结当前评测集？', exact: true }).getByRole('button', { name: /^确\s*定$/ }).click();
  await until(async () => (await get(owner, `${setUrl}/versions`)).items.length === 1, '冻结历史');
  await page.getByText('冻结版 V1', { exact: true }).waitFor();
  assert.equal((await get(owner, `${setUrl}?snapshot=1`)).questions[0].evidence[0].documentId, document);
  await page.getByText('可核验标准证据', { exact: true }).click();
  await page.getByText('按资料所列流程先审批。', { exact: true }).waitFor();
  await page.screenshot({ path: path.join(root, 'docs/evidence/knowledge-quality-desktop.png'), animations: 'disabled' });
  assert.equal(await page.getByRole('button', { name: '编辑题目', exact: true }).count(), 0);
  passed('网页标注和冻结保留正式证据版本，待标注草稿不能冻结，冻结页面只读');

  await page.getByText('检索评测', { exact: true }).click();
  await page.getByRole('button', { name: '新建检索运行', exact: true }).click();
  await page.getByRole('button', { name: '开始运行', exact: true }).waitFor();
  const runs = `${setUrl}/runs`;
  const runId = (await get(owner, `${runs}?snapshot=1`)).items[0].id;
  const runUrl = `${runs}/${runId}`;
  const postStep = (position) => owner.context.post(`${runUrl}/next`, { headers: owner.headers, data: { snapshot: 1, position } });
  assert.equal((await postStep(3)).status(), 409);
  const first = await Promise.all([postStep(1), postStep(1)]);
  for (const response of first) {
    assert.equal(response.status(), 200);
    assert.deepEqual(await response.json(), { status: 'RUNNING', remaining: 2, nextPosition: 3 });
  }
  assert.equal((await editor.context.get(`${runUrl}?snapshot=1`)).status(), 404);
  await page.getByText('检索评测', { exact: true }).click();
  await page.getByText('检索评测', { exact: true }).click();
  await page.getByRole('button', { name: '继续运行', exact: true }).click();
  await page.getByText('已处理 3 / 3 题', { exact: true }).waitFor();
  await page.getByText('证据召回率 @10 100.0%', { exact: true }).waitFor();
  const result = await get(owner, `${runUrl}?snapshot=1`);
  assert.equal(result.run.status, 'COMPLETE');
  assert.equal(result.completed, 3);
  assert.equal(result.rows[0].hits[0].documentId, document);
  assert.equal(result.rows[0].hits[0].version, (await get(owner, `${setUrl}?snapshot=1`)).questions[0].evidence[0].version);
  assert.equal(result.zeroHitNoAnswer, 1);
  assert.equal(result.permissionPending, 1);
  await page.getByText('查看逐题结果', { exact: true }).click();
  await page.getByText('标准证据 1/1', { exact: true }).waitFor();
  passed('MySQL 并发重试只记录一次，运行可恢复，逐题真实命中与无答案及权限待测分开');

  await page.screenshot({ path: path.join(root, 'docs/evidence/evaluation-run-desktop.png'), animations: 'disabled', fullPage: true });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.getByText('证据召回率 @10 100.0%', { exact: true }).scrollIntoViewIfNeeded();
  await page.screenshot({ path: path.join(root, 'docs/evidence/evaluation-run-mobile.png'), animations: 'disabled' });
  await page.setViewportSize({ width: 1440, height: 1000 });
  passed('检索运行在 390px 页面无横向溢出');

  const doc = await get(owner, `/api/documents/${document}`);
  await change(owner, 'put', `/api/documents/${document}/access`, { restricted: true, userIds: [editorId], version: doc.version });
  await page.getByText('证据权限或版本已变化', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await page.getByText('按资料所列流程先审批。', { exact: true }).count(), 0);
  const redacted = await get(owner, `${runUrl}?snapshot=1`);
  assert.equal(redacted.scored, 0);
  assert.equal(redacted.recallAt10, null);
  assert.deepEqual(redacted.rows[0].hits, []);
  assert.equal(redacted.rows[0].outcome, 'CURRENTLY_HIDDEN');
  passed('标准证据权限变化后，冻结版隐藏题目、答案和证据引用');

  await page.getByRole('tab', { name: '缺口处理', exact: true }).click();
  await page.getByRole('button', { name: '标记已解决', exact: true }).click();
  await page.getByLabel('处理说明', { exact: true }).fill('已整理并发布审批流程。');
  await saveDialog('填写处理说明');
  assert.equal((await get(editor, `${base}/knowledge-gaps`)).items[0].status, 'RESOLVED');
  await page.getByRole('tab', { name: '我的知识缺口', exact: true }).click();
  await page.getByRole('button', { name: '提交知识缺口', exact: true }).click();
  await page.getByLabel('缺口标题', { exact: true }).fill('待核对报表');
  await page.getByLabel('需要补充什么', { exact: true }).fill('请补充报表填写样例。');
  await saveDialog('提交知识缺口');
  await page.getByText('待核对报表', { exact: true }).waitFor();
  await page.setViewportSize({ width: 390, height: 844 });
  const withdrawal = page.getByRole('button', { name: '撤回缺口', exact: true });
  const box = await withdrawal.boundingBox();
  assert.ok(box && box.x >= 0 && box.x + box.width <= 390);
  await withdrawal.click();
  await page.getByRole('dialog', { name: '撤回这条知识缺口？', exact: true }).getByRole('button', { name: /^确\s*定$/ }).click();
  await page.getByText('已撤回', { exact: true }).waitFor();
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, 'docs/evidence/knowledge-quality-mobile.png'), fullPage: true, animations: 'disabled' });
  assert.deepEqual(errors, []);
  passed('真实页面完成处理、提交和撤回，员工可见结果，390px页面无横向溢出');
  report('knowledge-quality');
}

run(main, 'knowledge-quality');
