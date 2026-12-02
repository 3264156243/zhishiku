const { randomUUID } = require('crypto');
const { assert, path, root, setup, login, password, upload, get, change, openUi, until, passed, report, run } = require('./governance-e2e-support.cjs');

async function quality(page) {
  await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
  await page.locator('.nav-secondary>summary').click();
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '知识质量', exact: true }).click();
}

async function select(page, scope, label, option) {
  const control = scope.getByRole('combobox', { name: label, exact: true });
  await control.focus();
  await control.press('ArrowDown');
  await page.locator('.ant-select-dropdown:visible').getByText(option, { exact: true }).click();
}

async function main() {
  const { owner, editor, editorName, library } = await setup('permission');
  const outsideName = 'qa_permission_outside';
  await change(owner, 'post', '/api/admin/users', { username: outsideName, displayName: '无库权限测试', password });
  const outsider = await login(outsideName, password);
  const ownerId = (await get(owner, '/api/auth/me')).id;
  const title = '专项白名单检索证据';
  const document = await upload(editor, owner, library, title);
  const current = await get(owner, `/api/documents/${document}`);
  await change(owner, 'put', `/api/documents/${document}/access`, { restricted: true, version: current.version, userIds: [ownerId] });
  const documented = await get(owner, `/api/documents/${document}`);
  assert.equal((await editor.context.get(`/api/documents/${document}`)).status(), 404);
  const libraryPath = `/api/libraries/${library}`;
  const set = await (await change(owner, 'post', `${libraryPath}/evaluation-sets`, { name: '权限检索专项' })).json();
  const setUrl = `${libraryPath}/evaluation-sets/${set.id}`;
  for (const [position, scenario, question] of [[1, 'NO_LIBRARY_ACCESS', '拒绝访问不可读知识库'], [2, 'DOCUMENT_RESTRICTED', title]]) {
    await change(owner, 'put', `${setUrl}/questions/${position}`, { version: position - 1, question, scenario, expectedAnswer: '', evidence: [] });
  }
  await change(owner, 'post', `${setUrl}/freeze`, { version: 2 });
  const evaluation = await (await change(owner, 'post', `${setUrl}/runs`, { snapshot: 1, requestId: randomUUID() })).json();
  const evaluationUrl = `${setUrl}/runs/${evaluation.id}`;
  for (const position of [1, 2]) await change(owner, 'post', `${evaluationUrl}/next`, { snapshot: 1, position });
  const trialsUrl = `${evaluationUrl}/permission-trials`;
  const inboxUrl = '/api/evaluation-permission-tasks';

  const manager = await openUi();
  const errors = [];
  manager.on('pageerror', error => errors.push(error.message));
  await quality(manager);
  await select(manager, manager, '选择评测集', '权限检索专项');
  await select(manager, manager, '评测集版本', '冻结版 V1');
  await manager.getByText('检索评测', { exact: true }).click();
  await manager.getByText('权限题实测', { exact: true }).click();
  async function assign(scenario, username, needsDocument) {
    const row = manager.getByRole('row').filter({ has: manager.getByRole('cell', { name: scenario, exact: true }) });
    await row.getByRole('button', { name: '分派验证', exact: true }).click();
    const dialog = manager.getByRole('dialog', { name: '分派权限验证' });
    await dialog.getByLabel('测试账号', { exact: true }).fill(username);
    if (needsDocument) {
      await dialog.locator('.ant-select:not(.ant-select-loading)').waitFor();
      await select(manager, dialog, '白名单资料', `${title}（版本 ${documented.version}）`);
    }
    await dialog.getByRole('button', { name: /^分\s*派$/ }).click();
    await dialog.waitFor({ state: 'hidden' });
    await row.getByText('待测试账号执行', { exact: true }).waitFor();
  }
  await assign('无库访问权限', outsideName, false);
  await assign('文档白名单', editorName, true);
  passed('管理者在页面分别分派两类权限题，白名单选择实际命中版本');

  const [outsideTask] = await get(outsider, inboxUrl);
  const [editorTask] = await get(editor, inboxUrl);
  assert.deepEqual(Object.keys(outsideTask).sort(), ['id', 'issuedAt']);
  assert.deepEqual(Object.keys(editorTask).sort(), ['id', 'issuedAt']);
  assert.equal((await outsider.context.get(`${trialsUrl}?snapshot=1`)).status(), 404);
  assert.equal((await outsider.context.post(`${inboxUrl}/${editorTask.id}/execute`, { headers: outsider.headers, data: {} })).status(), 404);
  assert.equal((await editor.context.post(`${inboxUrl}/${editorTask.id}/execute`, { data: {} })).status(), 403);

  for (const [username, task, mobile] of [[outsideName, outsideTask, true], [editorName, editorTask, false]]) {
    const page = await openUi(username, password);
    page.on('pageerror', error => errors.push(error.message));
    await quality(page);
    if (mobile) await page.setViewportSize({ width: 390, height: 844 });
    await page.getByRole('button', { name: '我的权限验证', exact: true }).click();
    const drawer = page.getByRole('dialog', { name: '我的权限验证' });
    await drawer.getByText(`#${task.id}`, { exact: true }).waitFor();
    assert.equal(await drawer.getByText(title).count(), 0);
    if (mobile) {
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
      await page.screenshot({ path: path.join(root, 'docs/evidence/evaluation-permission-mobile.png'), animations: 'disabled' });
    }
    await drawer.getByRole('button', { name: '执行验证', exact: true }).click();
    await drawer.getByText('暂无待执行的验证任务', { exact: true }).waitFor();
  }
  passed('无库账号和库内白名单受限账号用独立浏览器会话执行，任务不暴露库与资料，且禁止代执行');
  await until(async () => {
    const results = await get(owner, `${trialsUrl}?snapshot=1`);
    return results.length === 2 && results.every(row => row.status === 'PROTECTED');
  }, '双场景符合预期');
  await manager.getByText('符合预期', { exact: true }).last().waitFor();
  const summary = await get(owner, `${evaluationUrl}?snapshot=1`);
  assert.equal(summary.recallAt10, null);
  assert.equal(summary.scored, 0);
  await manager.screenshot({ path: path.join(root, 'docs/evidence/evaluation-permission-desktop.png'), fullPage: true, animations: 'disabled' });
  assert.deepEqual(errors, []);
  passed('两个权限结果分别回写，可从管理页面查询，不计入证据召回率');
  report('evaluation-permission');
}

run(main, 'evaluation-permission');
