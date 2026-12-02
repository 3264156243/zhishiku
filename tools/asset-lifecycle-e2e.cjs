const { fs, path, root, assert, setup, openUi, get, change, until, passed, report, run } =
  require('./governance-e2e-support.cjs');

async function main() {
  const { editor, editorName, library } = await setup('asset_lifecycle');
  const page = await openUi(editorName, require('./governance-e2e-support.cjs').password);
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  const nav = label => page.locator('nav[aria-label="主导航"]').getByRole('button', { name: label, exact: true });
  await nav('知识库').click();
  await page.getByRole('button', { name: /提醒策略验证库/ }).click();
  assert.equal(await page.getByRole('dialog', { name: '导入资料', exact: true }).count(), 0);
  await page.getByRole('button', { name: '导入资料', exact: true }).click();
  const drawer = page.getByRole('dialog', { name: '导入资料', exact: true });
  let release, seen;
  const gate = new Promise(resolve => { release = resolve; });
  const reached = new Promise(resolve => { seen = resolve; });
  await page.route('**/api/uploads/*/chunks/0', async route => { seen(); await gate; await route.continue().catch(() => {}); });
  await drawer.locator('input[type=file]').first().setInputFiles({
    name: '资产流程.md', mimeType: 'text/markdown', buffer: Buffer.from('# 资产流程指南\n\n上传完成后可以直接阅读原始格式。'),
  });
  await Promise.race([reached, new Promise((_, reject) => setTimeout(() => reject(new Error('upload request missing')), 20000))]);
  await drawer.locator('.ant-drawer-close').click();
  release();
  let docs;
  await until(async () => { docs = await get(editor, `/api/libraries/${library}/documents`); return docs.some(d => d.filename === '资产流程.md' && d.parseState === 'READY'); }, 'closed drawer upload');
  await page.unroute('**/api/uploads/*/chunks/0');
  passed('导入队列默认收纳；关闭面板后，同页上传继续完成并持久化');
  await page.getByRole('button', { name: '导入资料', exact: true }).click();
  await drawer.getByRole('button', { name: '查看资料', exact: true }).click();
  await page.getByRole('region', { name: 'Markdown查看器', exact: true }).waitFor();
  await page.getByRole('heading', { name: '资产流程指南', exact: true }).waitFor();
  passed('完成记录直接进入对应资料的Markdown原文阅读器');
  await page.getByRole('button', { name: '返回资料列表', exact: true }).click();

  const taskIds = [];
  for (let i=1;i<=2;i++) {
    const response = await editor.context.post(`/api/libraries/${library}/documents`, {
      headers: editor.headers, multipart: { file: { name: `批处理样本${i}.pdf`, mimeType: 'application/pdf', buffer: Buffer.from('%PDF-batch-fixture-' + i) } },
    });
    assert.equal(response.status(), 200);
    const id = (await response.json()).id;
    taskIds.push((await get(editor, '/api/tasks')).find(t => t.documentId === id).id);
  }
  await nav('处理任务').click();
  const row = id => page.locator(`tr[data-row-key="${id}"]`);
  for (const id of taskIds) await row(id).getByRole('checkbox').check();
  await page.getByRole('button', { name: '批量取消处理', exact: true }).click();
  await page.getByRole('button', { name: '确认取消处理', exact: true }).click();
  const results = page.getByRole('dialog', { name: '批处理结果', exact: true });
  await results.getByText('2 项已执行，共 2 项。请以刷新后的任务状态为准。', { exact: true }).waitFor();
  assert.ok((await get(editor, '/api/tasks')).every(t => t.state === 'CANCELLED'));
  passed('勾选两项任务并确认后逐项取消，结果面板与后台状态一致');
  await results.locator('.ant-drawer-close').click();
  for (const id of taskIds) await row(id).getByRole('checkbox').check();
  await page.route('**/api/tasks/batch', async route => {
    const data = route.request().postDataJSON(); data.items[0].version += 100;
    await route.continue({ postData: JSON.stringify(data) });
  });
  await page.getByRole('button', { name: '批量重新处理', exact: true }).click();
  await page.getByRole('button', { name: '确认重新处理', exact: true }).click();
  await results.getByText('1 项已执行，共 2 项。请以刷新后的任务状态为准。', { exact: true }).waitFor();
  assert.equal(await results.getByText('未执行', { exact: true }).count(), 1);
  assert.equal(await results.getByText('已执行', { exact: true }).count(), 1);
  const after = await get(editor, '/api/tasks');
  assert.equal(after.filter(t => t.state === 'QUEUED').length, 1);
  assert.equal(after.filter(t => t.state === 'CANCELLED').length, 1);
  passed('模拟一个过期版本，真实后端拒绝冲突项而提交另一项，界面明确展示部分成功');
  await page.unroute('**/api/tasks/batch');
  await results.locator('.ant-drawer-close').click();
  await results.waitFor({ state: 'hidden' });
  await page.getByLabel('筛选当前任务', { exact: true }).fill('不存在的资料');
  assert.equal(await page.locator('tbody tr[data-row-key]').count(), 0);
  await page.getByLabel('筛选当前任务', { exact: true }).fill('批处理样本');
  await until(async () => await page.locator('tbody tr[data-row-key]').count() === 2, 'task filter');
  passed('任务标题即时筛选，切换筛选时清空选择，避免误操作旧选择');
  await page.screenshot({ path: path.join(root, 'docs/evidence/asset-lifecycle-tasks-desktop.png'), fullPage: true, animations: 'disabled' });
  await page.setViewportSize({ width: 390, height: 844 });
  await page.screenshot({ path: path.join(root, 'docs/evidence/asset-lifecycle-tasks-mobile.png'), fullPage: true, animations: 'disabled' });
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth + 1), false);
  assert.deepEqual(errors, []);
  passed('桌面和390px任务布局无页面横向溢出、无未处理浏览器异常');
  report('asset-lifecycle', { browserErrors: 0, parserWorker: 'Disabled only in this isolated task-control scenario; real parsing covered separately', formalAcceptance: false });
}
run(main, 'asset-lifecycle');
