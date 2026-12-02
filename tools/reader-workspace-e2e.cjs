const { fs, path, root, assert, setup, login, get, change, openUi, until, password, passed: recordPassed, report, run } = require('./governance-e2e-support.cjs');
let completed = 0;
function passed(name) { recordPassed(name); console.log(`reader workspace ${++completed}: ${name}`); }
async function chooseTheme(page, label, mode) {
  await page.getByRole('button', { name: '切换外观', exact: true }).click();
  await page.getByRole('menuitem', { name: label, exact: true }).click();
  await until(async () => await page.locator('html').getAttribute('data-theme') === mode, 'theme applied');
  await page.getByRole('menuitem', { name: label, exact: true }).waitFor({ state: 'hidden' });
}
async function main() {
  const { owner, editor, editorId, editorName, library } = await setup('reader_workspace');
  const folder = path.join(root, '.local/reader-fixtures');
  const specs = [
    { key: 'TXT', reader: '文本查看器', filename: '文本.txt', buffer: Buffer.from('这是可调整字号和行距的原始文本。\n第二段保留原文。') },
    { key: 'MD', reader: 'Markdown查看器', filename: '指南.md', buffer: Buffer.from('# 阅读指南\n\n唯一批注摘录，用于保存个人思考。\n\n## 流程说明\n\n保持格式和阅读顺序。') },
    { key: 'PDF', reader: 'PDF阅读器', filename: '手册.pdf', fixture: '两页手册.pdf' },
    { key: 'DOCX', reader: 'Word查看器', filename: '制度.docx', fixture: '制度.docx' },
    { key: 'XLSX', reader: 'Excel查看器', filename: '标准.xlsx', fixture: '标准.xlsx' },
    { key: 'PPTX', reader: 'PPT查看器', filename: '培训.pptx', fixture: '培训.pptx' },
    { key: 'PNG', reader: '图片查看器', filename: '照片.png', fixture: '无字照片.png' },
    { key: 'JPG', reader: '图片查看器', filename: '扫描.jpg', fixture: '扫描.jpg' },
    { key: 'JPEG', reader: '图片查看器', filename: '不同照片.jpeg', fixture: '不同照片.jpeg' },
  ];
  for (const spec of specs) {
    spec.title = '阅读器验收' + spec.key;
    spec.name = spec.title + '.' + spec.filename.split('.').pop();
    const response = await editor.context.post(`/api/libraries/${library}/documents`, { headers: editor.headers,
      multipart: { file: { name: spec.name, mimeType: 'application/octet-stream', buffer: spec.buffer ?? fs.readFileSync(path.join(folder, spec.fixture)) } } });
    assert.equal(response.status(), 200, spec.key + ' import');
    spec.id = (await response.json()).id;
  }
  const deadline = Date.now() + 90000;
  while (true) {
    const documents = await get(owner, `/api/libraries/${library}/documents`);
    assert.ok(documents.every(d => d.parseState !== 'FAILED'), 'real fixture parsing');
    if (specs.every(s => documents.some(d => d.id === s.id && d.parseState === 'READY'))) break;
    if (Date.now() >= deadline) throw new Error('real originals did not become ready');
    await new Promise(resolve => setTimeout(resolve, 250));
  }
  for (const spec of specs) {
    const doc = await get(editor, `/api/documents/${spec.id}`);
    await change(editor, 'post', `/api/documents/${spec.id}/transition`, { action: 'submit', version: doc.version });
    const pending = await get(owner, `/api/documents/${spec.id}`);
    await change(owner, 'post', `/api/documents/${spec.id}/transition`, { action: 'approve', version: pending.version });
  }
  passed('全部支持扩展名TXT/MD/PDF/DOCX/XLSX/PPTX/PNG/JPG/JPEG真实原件导入、处理及独立审核发布');
  const page = await openUi(); const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
  assert.equal(await page.locator('.topbar').getByRole('button', { name: '切换外观', exact: true }).count(), 1);
  await page.getByRole('button', { name: '账号菜单', exact: true }).click();
  assert.equal(await page.getByRole('menuitem', { name: /外观/ }).count(), 0);
  await page.keyboard.press('Escape');
  await chooseTheme(page, '浅色', 'light');
  const light = await page.evaluate(() => getComputedStyle(document.documentElement).getPropertyValue('--canvas').trim());
  assert.equal(light, '#eeece7');
  await chooseTheme(page, '深色', 'dark');
  const dark = await page.evaluate(() => getComputedStyle(document.documentElement).getPropertyValue('--canvas').trim());
  assert.equal(dark, '#292b2c');
  await page.reload(); await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
  assert.equal(await page.locator('html').getAttribute('data-theme'), 'dark');
  await chooseTheme(page, '浅色', 'light');
  passed('主题控件与通知账号并列，账号菜单不再包含外观，暖灰/石墨色板及持久化生效');
  const reader = page.getByRole('main', { name: '资料阅读器', exact: true });
  async function open(spec) {
    if (await reader.isVisible()) await reader.getByRole('button', { name: '返回资料列表', exact: true }).click();
    await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '搜索资料', exact: true }).click();
    await page.getByLabel('搜索关键词', { exact: true }).fill(spec.title);
    await page.getByRole('region', { name: '资料搜索' }).getByRole('button', { name: '搜索', exact: true }).click();
    await page.locator('.search-result').getByRole('button', { name: spec.title, exact: true }).click();
    await reader.waitFor();
    await reader.getByRole('region', { name: spec.reader, exact: true }).waitFor();
    assert.equal(await page.getByRole('navigation', { name: '主导航' }).isVisible(), false);
    const box = await reader.boundingBox(); assert.ok(box.x === 0 && box.y === 0 && box.width === page.viewportSize().width && box.height === page.viewportSize().height);
    return reader.getByRole('region', { name: spec.reader, exact: true });
  }
  for (const spec of specs) {
    const viewer = await open(spec);
    if (spec.key === 'TXT') {
      await viewer.locator('.source-text').waitFor();
      assert.ok((await viewer.locator('.source-text').innerText()).includes('这是可调整字号和行距的原始文本。'));
      await viewer.getByRole('combobox', { name: '文本字号', exact: true }).focus();
      await page.keyboard.press('ArrowDown');
      await page.locator('.ant-select-dropdown:visible').getByText('20号', { exact: true }).click();
      assert.equal(await viewer.locator('.source-text').evaluate(el => getComputedStyle(el).fontSize), '20px');
      await viewer.getByRole('combobox', { name: '文本行距', exact: true }).waitFor();
    } else if (spec.key === 'MD') {
      await viewer.getByRole('heading', { name: '阅读指南', exact: true }).waitFor();
      await reader.getByRole('button', { name: '文档目录', exact: true }).click();
      const toc = page.getByRole('dialog', { name: '文档目录', exact: true });
      assert.equal(await toc.getAttribute('aria-modal'), 'false');
      await toc.getByRole('button', { name: '流程说明', exact: true }).click();
      await toc.getByRole('button', { name: '关闭浮动面板', exact: true }).click();
      await viewer.getByText('Markdown 源码', { exact: true }).click();
      assert.ok((await viewer.locator('.source-text').innerText()).includes('# 阅读指南'));
      await viewer.getByText('源文件', { exact: true }).click();
    } else if (['PDF', 'PNG', 'JPG', 'JPEG'].includes(spec.key)) {
      await viewer.locator('.source-image').waitFor();
      await until(async () => await viewer.locator('.source-image').evaluate(img => img.complete && img.naturalWidth > 0), 'original raster ready');
      await viewer.getByRole('button', { name: '预览100%显示', exact: true }).click();
      await viewer.getByRole('button', { name: '放大原件', exact: true }).click();
      await viewer.getByRole('button', { name: '旋转原件', exact: true }).click();
      assert.ok((await viewer.locator('.source-image').getAttribute('style')).includes('rotate(90deg)'));
      await viewer.getByRole('button', { name: '拖动画布', exact: true }).click();
      assert.equal(await viewer.getByRole('button', { name: '拖动画布', exact: true }).getAttribute('aria-pressed'), 'true');
      await viewer.getByRole('button', { name: '拖动画布', exact: true }).click();
      for (let turn = 0; turn < 3; turn++) await viewer.getByRole('button', { name: '旋转原件', exact: true }).click();
      if (spec.key === 'PDF') {
        await viewer.getByRole('button', { name: '下一页', exact: true }).click();
        await until(async () => await viewer.getByRole('spinbutton', { name: '跳转页', exact: true }).inputValue() === '2', 'PDF page 2');
        await viewer.locator('.source-image').waitFor();
        await until(async () => await viewer.locator('.source-image').evaluate(img => img.complete && img.naturalWidth > 0), 'second PDF page rendered');
        await page.mouse.move(0, 0);
        await page.screenshot({ path: path.join(root, 'docs/evidence/reader-workspace-pdf.png'), fullPage: true });
      }
    } else {
      await viewer.locator('iframe.source-office').waitFor();
      assert.equal(await viewer.locator('iframe').getAttribute('sandbox'), '');
      assert.ok((await viewer.locator('iframe').getAttribute('srcdoc')).includes("default-src 'none'"));
      if (spec.key === 'DOCX') await viewer.frameLocator('iframe').getByText('差旅住宿上限500元，需部门审批。', { exact: true }).waitFor();
      if (spec.key === 'XLSX') {
        await viewer.getByRole('button', { name: '下一个工作表', exact: true }).click();
        await viewer.frameLocator('iframe').getByText('第二表的费用说明', { exact: true }).waitFor();
        await page.screenshot({ path: path.join(root, 'docs/evidence/reader-workspace-excel.png'), fullPage: true });
      }
      if (spec.key === 'PPTX') {
        await viewer.getByRole('button', { name: '下一张幻灯片', exact: true }).click();
        await viewer.frameLocator('iframe').getByText('第二张幻灯片流程', { exact: true }).waitFor();
      }
      const markup = await viewer.locator('iframe').getAttribute('srcdoc');
      await viewer.getByRole('button', { name: '放大原件', exact: true }).click();
      assert.equal(await viewer.locator('iframe').getAttribute('srcdoc'), markup, 'Office zoom preserves frame document');
    }
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    passed(`${spec.key}专用${spec.reader}在全视窗原件工作区显示，格式对应控件真实可用`);
  }
  const md = specs.find(s => s.key === 'MD');
  const viewer = await open(md);
  await reader.getByRole('button', { name: '个人批注', exact: true }).click();
  const annotations = page.getByRole('dialog', { name: '个人批注', exact: true });
  await annotations.getByRole('button', { name: '新建批注', exact: true }).click();
  await annotations.getByLabel('批注原文摘录', { exact: true }).fill('唯一批注摘录');
  await annotations.getByLabel('个人批注内容', { exact: true }).fill('仍未保存的个人思考');
  const before = await viewer.boundingBox();
  await reader.getByRole('button', { name: '资料信息', exact: true }).click();
  const discard = page.getByRole('dialog', { name: '放弃未保存的个人批注？', exact: true });
  await discard.getByRole('button', { name: '继续编辑', exact: true }).click();
  await discard.waitFor({ state: 'hidden' });
  assert.equal(await annotations.getByLabel('个人批注内容', { exact: true }).inputValue(), '仍未保存的个人思考');
  assert.equal(await page.locator('[data-reader-panel]').count(), 1);
  await annotations.getByRole('button', { name: '保存批注', exact: true }).click();
  await annotations.getByText('仍未保存的个人思考', { exact: true }).waitFor();
  await until(async () => await annotations.getByRole('button', { name: '新建批注', exact: true }).isEnabled(), 'annotation save settled');
  await reader.getByRole('button', { name: '资料信息', exact: true }).click();
  const info = page.getByRole('dialog', { name: '资料信息', exact: true });
  await info.waitFor();
  assert.equal(await page.locator('[data-reader-panel]').count(), 1);
  const after = await viewer.boundingBox(); assert.deepEqual(after, before);
  await reader.getByRole('button', { name: '资料评论', exact: true }).click();
  const comments = page.getByRole('dialog', { name: '资料讨论', exact: true });
  await comments.getByLabel('评论内容', { exact: true }).fill('尚未发表的讨论草稿');
  await reader.getByRole('button', { name: '返回资料列表', exact: true }).click();
  const leave = page.getByRole('dialog', { name: '当前修改尚未保存，确定关闭资料？', exact: true });
  await leave.getByRole('button', { name: '继续编辑', exact: true }).click();
  await leave.waitFor({ state: 'hidden' });
  assert.equal(await comments.getByLabel('评论内容', { exact: true }).inputValue(), '尚未发表的讨论草稿');
  await comments.getByRole('button', { name: '发表评论', exact: true }).click();
  await comments.getByText('尚未发表的讨论草稿', { exact: true }).waitFor();
  await comments.getByRole('button', { name: '关闭浮动面板', exact: true }).click();
  passed('阅读工具使用互斥非模态浮窗，不挤压原文；批注切换和讨论离开均保护草稿，保存发表正常');
  await reader.getByRole('button', { name: '更多操作', exact: true }).click();
  const manage = page.getByRole('dialog', { name: '资料管理', exact: true });
  await manage.getByRole('button', { name: '内容版本', exact: true }).click();
  const versions = page.getByRole('dialog', { name: '内容版本', exact: true });
  await versions.waitFor();
  const stack = await page.evaluate(() => ({ panel: Number(getComputedStyle(document.querySelector('[data-reader-panel]')).zIndex), modal: Number(getComputedStyle(document.querySelector('.ant-modal-wrap')).zIndex) }));
  assert.ok(stack.modal > stack.panel);
  await versions.getByRole('button', { name: '开始编辑', exact: true }).click();
  await versions.getByText('当前窗口正在编辑', { exact: true }).waitFor();
  await versions.locator('.ant-modal-close').click();
  await versions.waitFor({ state: 'hidden' });
  await until(async () => !(await get(owner, `/api/documents/${md.id}/edit-lease`)).active, 'editing lease closed');
  await manage.getByRole('button', { name: '关闭浮动面板', exact: true }).click();
  passed('管理浮窗低于版本编辑对话框，版本操作可取得编辑占用并在关闭后释放');
  await chooseTheme(page, '深色', 'dark');
  await page.screenshot({ path: path.join(root, 'docs/evidence/reader-workspace-markdown-dark.png'), fullPage: true });
  await reader.getByRole('button', { name: '个人批注', exact: true }).click();
  await annotations.getByRole('button', { name: '定位原文', exact: true }).click();
  await until(async () => await page.evaluate(() => CSS.highlights.has('knowledge-personal-annotation')), 'annotation original highlight');
  passed('深色阅读纸面与独立主题控件正常，已保存批注仍能定位原文');
  const mention = await (await change(editor, 'post', `/api/documents/${md.id}/comments`, { body: '同资料通知深链定位验证', mentions: ['admin'] })).json();
  await reader.getByRole('button', { name: '个人批注', exact: true }).click();
  await annotations.getByRole('button', { name: '编辑批注', exact: true }).click();
  await annotations.getByLabel('个人批注内容', { exact: true }).fill('通知跳转前未保存的草稿');
  await until(async () => (await get(owner, '/api/workspace/signals')).items.some(n => n.kind === 'MENTION'), 'mention notification');
  await reader.getByRole('button', { name: /^通知/ }).click();
  const inbox = page.getByRole('dialog', { name: '通知', exact: true });
  await inbox.getByRole('button', { name: '刷新通知', exact: true }).click();
  const noticeRow = inbox.locator('.workspace-notices li').filter({ hasText: '评论提及' });
  await noticeRow.getByRole('button', { name: /^查\s*看$/ }).click();
  const reopen = page.getByRole('dialog', { name: '当前修改尚未保存，确定切换资料？', exact: true });
  await reopen.getByRole('button', { name: '继续编辑', exact: true }).click();
  await reopen.waitFor({ state: 'hidden' });
  assert.equal((await get(owner, '/api/workspace/signals')).items.find(n => n.kind === 'MENTION').read, false);
  assert.equal(await annotations.getByLabel('个人批注内容', { exact: true }).inputValue(), '通知跳转前未保存的草稿');
  await noticeRow.getByRole('button', { name: /^查\s*看$/ }).click();
  await reopen.getByRole('button', { name: '放弃修改并切换', exact: true }).click();
  await inbox.waitFor({ state: 'hidden' });
  await comments.locator('.comment-card-highlight').getByText('同资料通知深链定位验证', { exact: true }).waitFor();
  await until(async () => (await get(owner, '/api/workspace/signals')).items.find(n => n.kind === 'MENTION').read, 'mention marked after navigation');
  assert.equal(await page.getByRole('dialog', { name: '放弃未保存的个人批注？', exact: true }).count(), 0);
  await comments.getByRole('button', { name: '关闭浮动面板', exact: true }).click();
  passed('同资料通知取消时保留草稿且不标已读，确认后仅一次提示并真实定位评论、成功标已读');
  await page.setViewportSize({ width: 390, height: 844 });
  await reader.getByRole('button', { name: '个人批注', exact: true }).click();
  await annotations.getByText('仍未保存的个人思考', { exact: true }).waitFor();
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  const panelBox = await annotations.boundingBox();
  assert.ok(panelBox.x >= 0 && panelBox.x + panelBox.width <= 390 && panelBox.y >= 0 && panelBox.y + panelBox.height <= 844);
  await page.screenshot({ path: path.join(root, 'docs/evidence/reader-workspace-mobile.png'), fullPage: true });
  await annotations.getByRole('button', { name: '关闭浮动面板', exact: true }).click();
  const pdfViewer = await open(specs.find(s => s.key === 'PDF'));
  await pdfViewer.locator('.source-image').waitFor();
  await pdfViewer.getByRole('button', { name: '下一页', exact: true }).click();
  await until(async () => await pdfViewer.getByRole('spinbutton', { name: '跳转页', exact: true }).inputValue() === '2', 'mobile PDF page');
  await pdfViewer.locator('.source-image').waitFor();
  await until(async () => await pdfViewer.locator('.source-image').evaluate(img => img.complete && img.naturalWidth > 0), 'mobile second page rendered');
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.mouse.move(0, 0);
  await page.screenshot({ path: path.join(root, 'docs/evidence/reader-workspace-mobile-pdf.png'), fullPage: true });
  passed('390px浮窗受限于视口，原文保持主视图，手机PDF翻页与全部缩放入口可用');
  await pdfViewer.getByRole('button', { name: '预览100%显示', exact: true }).click();
  const stage = pdfViewer.locator('.source-stage');
  await until(async () => await stage.evaluate(el => el.scrollWidth > el.clientWidth), 'mobile zoom overflow remains inside canvas');
  await pdfViewer.getByRole('button', { name: '拖动画布', exact: true }).click();
  const canvas = await stage.boundingBox();
  const oldLeft = await stage.evaluate(el => el.scrollLeft);
  await page.mouse.move(canvas.x + canvas.width * .7, canvas.y + canvas.height * .4);
  await page.mouse.down();
  await page.mouse.move(canvas.x + canvas.width * .3, canvas.y + canvas.height * .4, { steps: 8 });
  await page.mouse.up();
  assert.ok((await stage.evaluate(el => el.scrollLeft)) > oldLeft);
  passed('放大后的PDF可在画布内实际拖动平移，页面本身不产生横向溢出');

  assert.deepEqual(errors, []);
  report('reader-workspace', { supportedExtensions: specs.map(s => s.key), browserErrors: 0, backendBusinessChanges: false });
}
run(main, 'reader-workspace');
