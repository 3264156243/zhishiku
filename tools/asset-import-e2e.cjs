const { fs, path, root, assert, setup, openUi, get, change, until, password, passed, report, run } =
  require('./governance-e2e-support.cjs');

async function main() {
  const { owner, editor, editorName, library } = await setup('asset_import');
  const page = await openUi(editorName, password);
  const errors = []; page.on('pageerror', error => { errors.push(error.message); console.error('Browser error: ' + error.message); });
  const specs = [
    { file: '制度.docx', region: 'Word查看器' },
    { file: '文字.pdf', region: 'PDF阅读器' },
    { file: '无字照片.png', region: '图片查看器' },
  ];
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '知识库', exact: true }).click();
  await page.getByRole('button', { name: /提醒策略验证库/ }).click();
  const openImport = async () => {
    await page.getByRole('button', { name: '导入资料', exact: true }).click();
    return page.getByRole('dialog', { name: '导入资料', exact: true });
  };
  let drawer = await openImport();
  await drawer.locator('input[type=file]').first().setInputFiles(specs.map(s => path.join(root, '.local/parser-fixtures', s.file)));
  let docs;
  const deadline = Date.now() + 60000;
  while (true) {
    docs = await get(editor, `/api/libraries/${library}/documents`);
    assert.ok(docs.every(d => d.parseState !== 'FAILED'));
    if (docs.length === 3 && docs.every(d => d.parseState === 'READY')) break;
    assert.ok(Date.now() < deadline, 'real asynchronous parsing timeout');
    await new Promise(resolve => setTimeout(resolve, 250));
  }
  await until(async () => await drawer.getByRole('button', { name: '查看资料', exact: true }).count() === 3, 'three completed upload links');
  await page.screenshot({ path: path.join(root, 'docs/evidence/asset-import-desktop.png'), fullPage: true, animations: 'disabled' });
  passed('网页多选DOCX、PDF和无字图片，经分片上传和真实本地处理服务全部就绪');
  const reader = page.getByRole('main', { name: '资料阅读器', exact: true });
  for (const spec of specs) {
    if (!(await drawer.isVisible())) drawer = await openImport();
    await drawer.getByRole('listitem').filter({ hasText: spec.file }).getByRole('button', { name: '查看资料', exact: true }).click();
    const viewer = reader.getByRole('region', { name: spec.region, exact: true });
    await viewer.waitFor();
    if (spec.file.endsWith('.docx')) {
      await viewer.frameLocator('iframe').getByText('差旅住宿上限500元，需部门审批。', { exact: true }).waitFor();
    } else {
      const image = viewer.locator('.source-image'); await image.waitFor();
      await until(async () => await image.evaluate(img => img.complete && img.naturalWidth > 0), spec.file + ' original preview');
    }
    await reader.getByRole('button', { name: '提交审核', exact: true }).click();
    const doc = docs.find(d => d.filename === spec.file);
    await until(async () => (await get(editor, `/api/documents/${doc.id}`)).status === 'PENDING', 'submitted');
    assert.equal((await editor.context.post(`/api/documents/${doc.id}/transition`, { headers: editor.headers, data: { action: 'approve', version: (await get(editor, `/api/documents/${doc.id}`)).version } })).status(), 403);
    const pending = await get(owner, `/api/documents/${doc.id}`);
    await change(owner, 'post', `/api/documents/${doc.id}/transition`, { action: 'approve', version: pending.version });
    await reader.getByRole('button', { name: '返回资料列表', exact: true }).click();
  }
  passed('三种完成记录分别打开对应原文阅读器，经网页提交和独立账号审核发布；作者自审被拒绝');
  const photo = docs.find(d => d.filename === '无字照片.png');
  assert.equal((await get(editor, `/api/documents/${photo.id}`)).content, '');
  assert.ok((await get(editor, '/api/search/fulltext?libraryId=' + library + '&q=' + encodeURIComponent('无字照片'))).items.some(d => d.id === photo.id));
  passed('无可识别文字的有效图片可发布，并通过文件标题检索');
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '搜索资料', exact: true }).click();
  await page.getByLabel('搜索关键词', { exact: true }).fill('差旅住宿');
  await page.getByRole('region', { name: '资料搜索' }).getByRole('button', { name: '搜索', exact: true }).click();
  await page.locator('.search-result').getByRole('button', { name: '制度', exact: true }).waitFor();
  passed('真实解析正文经独立审核后进入网页搜索结果');
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '知识库', exact: true }).click();
  if (await page.getByRole('button', { name: /提醒策略验证库/ }).isVisible()) await page.getByRole('button', { name: /提醒策略验证库/ }).click();
  drawer = await openImport();
  await until(async () => {
    const box = await drawer.boundingBox();
    return box && Math.abs(box.x) < 1 && box.width >= 389 && box.x + box.width <= 391;
  }, 'mobile import panel fully open');
  await page.screenshot({ path: path.join(root, 'docs/evidence/asset-import-mobile.png'), fullPage: true, animations: 'disabled' });
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth + 1), false);
  const bounds = await drawer.boundingBox(); assert.ok(bounds && bounds.width <= 390 && bounds.x >= -1 && bounds.x + bounds.width <= 391);
  assert.deepEqual(errors, []);
  passed('390px导入面板在视口内，真实处理与阅读全流程无未处理浏览器异常');
  report('asset-import', { parserWorker: 'Real local Python service', formalAcceptance: false, browserErrors: 0 });
}
run(main, 'asset-import');
