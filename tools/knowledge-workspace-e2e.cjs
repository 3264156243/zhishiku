const { assert, password, setup, upload, openUi, get, change, until, passed, report, run, path, root } =
  require('./governance-e2e-support.cjs');

async function main() {
  const { owner, editor, editorId, library } = await setup('knowledge_workspace');
  const sourceTitle = '差旅办公流程说明';
  const source = await upload(editor, owner, library, sourceTitle);
  async function addLibrary(name) {
    const result = await (await change(owner, 'post', '/api/libraries', { name, description: '' })).json();
    await change(owner, 'put', '/api/libraries/' + result.id + '/members', { userId: editorId, role: 'EDITOR' });
    return result.id;
  }
  const second = await addLibrary('第二差旅库');
  const outside = await addLibrary('范围外差旅库');
  const secondTitle = '差旅交通流程说明';
  await upload(editor, owner, second, secondTitle);
  const outsideTitle = '差旅范围外文件';
  await upload(editor, owner, outside, outsideTitle);
  const conversation = await (await change(owner, 'post', '/api/conversations', { libraryId: library, title: '差旅工作会话' })).json();
  let version = 0;
  for (let index = 0; index < 7; index++) {
    const detail = await (await change(owner, 'post', '/api/conversations/' + conversation.id + '/turns',
      { version, requestId: crypto.randomUUID(), question: '差旅' })).json();
    version = detail.conversation.version;
  }
  const alternate = await (await change(owner, 'post', '/api/conversations', { libraryId: second, title: '另一工作会话' })).json();
  const page = await openUi();
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  const navigate = name => page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name, exact: true }).click();
  await navigate('搜索资料');
  const libraries = await get(owner, '/api/libraries');
  const picker = page.getByRole('combobox', { name: '搜索知识库', exact: true });
  for (const id of [library, second]) {
    await picker.click();
    await page.locator('.ant-select-dropdown:visible').getByText(libraries.find(row => row.id === id).name, { exact: true }).click();
    await picker.press('Escape');
  }
  const searchInput = page.getByLabel('搜索关键词', { exact: true });
  await searchInput.fill('差旅');
  const popup = page.getByRole('dialog', { name: '搜索匹配建议' });
  await popup.getByRole('button', { name: '建议搜索：' + secondTitle, exact: true }).waitFor();
  assert.equal(await popup.getByRole('button', { name: '建议搜索：' + outsideTitle, exact: true }).count(), 0);
  await popup.getByRole('button', { name: '建议搜索：' + sourceTitle, exact: true }).click();
  await page.getByRole('article', { name: sourceTitle, exact: true }).waitFor();
  await page.getByRole('button', { name: /高级筛选/ }).click();
  const filterPanel = page.getByRole('dialog', { name: '高级筛选', exact: true });
  await filterPanel.getByRole('combobox', { name: '搜索文件类型' }).click();
  await page.locator('.ant-select-dropdown:visible').getByText('TXT', { exact: true }).click();
  await filterPanel.getByRole('button', { name: '完成筛选', exact: true }).click();
  await filterPanel.waitFor({ state: 'hidden' });
  await page.getByRole('article', { name: sourceTitle, exact: true }).waitFor();
  await page.getByRole('article', { name: sourceTitle, exact: true }).getByRole('button', { name: sourceTitle, exact: true }).click();
  await page.getByRole('heading', { name: sourceTitle, exact: true }).waitFor();
  await page.getByRole('button', { name: '返回资料列表', exact: true }).click();
  await page.getByRole('article', { name: sourceTitle, exact: true }).waitFor();
  assert.equal(await searchInput.inputValue(), sourceTitle);
  passed('多库实时建议限定所选范围，独立筛选面板修改条件并返回结果');

  await navigate('知识问答');
  await page.getByRole('button', { name: '差旅工作会话', exact: true }).click();
  const messages = page.getByRole('region', { name: '对话消息', exact: true });
  await messages.getByLabel('AI 回答', { exact: true }).first().waitFor();
  const composer = page.locator('.conversation-composer');
  const before = await composer.boundingBox();
  assert.ok(await messages.evaluate(node => node.scrollHeight > node.clientHeight));
  await messages.evaluate(node => { node.scrollTop = 0; });
  const after = await composer.boundingBox();
  assert.ok(before && after && Math.abs(before.y - after.y) <= 1);
  assert.ok(after.y + after.height <= 1001);
  assert.equal(await page.getByLabel('会话名称', { exact: true }).count(), 0);
  await page.getByRole('button', { name: '会话操作', exact: true }).click();
  await page.getByRole('menuitem', { name: '重命名会话', exact: true }).click();
  const rename = page.getByRole('dialog', { name: '重命名会话', exact: true });
  await rename.getByLabel('会话名称').fill('差旅办公会话');
  await rename.getByRole('button', { name: '保存名称', exact: true }).click();
  await rename.waitFor({ state: 'hidden' });
  await page.getByRole('heading', { name: '差旅办公会话', exact: true }).waitFor();
  passed('长对话使用独立消息滚动，输入区位置固定，会话管理通过菜单和弹窗完成');

  const question = page.getByLabel('问题或检索关键词', { exact: true });
  await question.fill('尚未发送的办公问题');
  await page.getByRole('button', { name: '另一工作会话', exact: true }).click();
  assert.equal(await question.inputValue(), '');
  await question.fill('另一份草稿');
  await page.getByRole('button', { name: '差旅办公会话', exact: true }).click();
  assert.equal(await question.inputValue(), '尚未发送的办公问题');
  await navigate('搜索资料');
  const unsaved = page.getByRole('dialog', { name: '当前修改尚未保存，确定离开？', exact: true });
  await unsaved.getByRole('button', { name: '继续编辑', exact: true }).click();
  await question.fill('');
  await page.getByRole('button', { name: '另一工作会话', exact: true }).click();
  assert.equal(await question.inputValue(), '另一份草稿');
  await question.fill('');
  await page.getByRole('button', { name: '差旅办公会话', exact: true }).click();
  assert.equal(await question.inputValue(), '');
  passed('切换会话保留各自未发送草稿，离开工作区提醒，可继续编辑');

  await question.fill('差旅');
  await question.press('Control+Enter');
  await until(async () => (await get(owner, '/api/conversations/' + conversation.id)).turns.length === 8, 'keyboard send saved');
  await until(async () => await question.inputValue() === '', 'composer cleared');
  await messages.getByRole('button', { name: sourceTitle, exact: true }).last().click();
  const reader = page.getByRole('dialog', { name: '引用原文', exact: true });
  await reader.locator('[data-citation-highlight]').waitFor();
  await reader.locator('.ant-drawer-close').click();
  await page.locator('.ant-drawer').waitFor({ state: 'hidden' });
  await page.getByRole('heading', { name: '差旅办公会话', exact: true }).waitFor();
  await page.screenshot({ path: path.join(root, '.local/knowledge-workspace-desktop.png'), animations: 'disabled' });
  passed('快捷键发送完成生成与保存，引用打开授权阅读器，返回保留当前会话');

  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole('button', { name: '打开会话列表', exact: true }).click();
  const side = page.getByRole('dialog', { name: '会话列表', exact: true });
  await side.getByRole('button', { name: '另一工作会话', exact: true }).click();
  await side.waitFor({ state: 'hidden' });
  await page.getByRole('heading', { name: '另一工作会话', exact: true }).waitFor();
  const mobileComposer = await composer.boundingBox();
  assert.ok(mobileComposer && mobileComposer.x >= 0 && mobileComposer.y + mobileComposer.height <= 845);
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, '.local/knowledge-workspace-mobile.png'), animations: 'disabled' });
  passed('390px 使用独立会话面板，选择后回到消息与输入区，页面无水平溢出');

  await page.getByRole('button', { name: '打开会话列表', exact: true }).click();
  await side.getByRole('button', { name: '差旅办公会话', exact: true }).click();
  await side.waitFor({ state: 'hidden' });
  const deny = route => route.fulfill({ status: 503, json: { message: 'synthetic failure' } });
  await page.route('**/api/conversations/' + conversation.id, deny);
  await page.getByText('会话当前不可用，历史内容已隐藏', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await page.getByLabel('AI 回答', { exact: true }).count(), 0);
  await page.unroute('**/api/conversations/' + conversation.id, deny);
  await page.getByRole('button', { name: '重试内容', exact: true }).click();
  await messages.getByRole('button', { name: sourceTitle, exact: true }).first().waitFor();
  const document = await get(owner, '/api/documents/' + source);
  await change(owner, 'put', '/api/documents/' + source + '/access',
    { restricted: true, userIds: [editorId], version: document.version });
  await until(async () => (await page.getByRole('button', { name: sourceTitle, exact: true }).count()) === 0, 'revoked source hidden');
  assert.deepEqual(errors, []);
  passed('服务故障隐藏旧消息并可恢复，来源撤权后旧来源在轮询复验后消失');
  report('knowledge-workspace', { schema: 'zhixu_security_test', model: 'mock-v1', conversation: conversation.id, alternate: alternate.id });
}

run(main, 'knowledge-workspace');
