const { fs, path, root, config, assert, get, change, until, setup, upload, openUi, passed, report, run } = require('./governance-e2e-support.cjs');

async function main() {
  const { owner, editor, editorId, library } = await setup('writing');
  const initial = '前文重点后文😀';
  const note = (await (await change(owner, 'post', '/api/notes', { title: '笔记编辑验证', content: initial, version: 0 })).json()).id;
  const page = await openUi(), errors = [], external = [];
  page.on('pageerror', error => errors.push(error.message));
  page.on('request', request => { if (request.url().includes('preview-test.invalid')) external.push(request.url()); });
  await page.route('**preview-test.invalid**', route => route.abort());
  await page.getByRole('button', { name: '我的笔记', exact: true }).click();
  await page.locator('.note-item').filter({ hasText: '笔记编辑验证' }).click();
  const input = page.getByRole('textbox', { name: '笔记正文', exact: true });
  const preview = page.getByRole('article', { name: '笔记排版预览', exact: true });
  async function selectRange(start, end) {
    await input.evaluate((element, range) => { element.focus(); element.setSelectionRange(range.start, range.end); }, { start, end });
  }
  async function saved(content) {
    await until(async () => (await get(owner, `/api/notes/${note}`)).content === content, 'note content persisted');
  }
  await input.waitFor();
  await selectRange(2, 4);
  await page.getByRole('button', { name: '加粗', exact: true }).click();
  assert.equal(await input.inputValue(), '前文**重点**后文😀');
  await input.press('Control+b');
  assert.equal(await input.inputValue(), initial);
  await selectRange(2, 4); await input.press('Control+i');
  assert.equal(await input.inputValue(), '前文*重点*后文😀');
  await saved('前文*重点*后文😀');
  passed('格式工具栏与Ctrl+B/Ctrl+I按选区编辑，保留周围中文和emoji并自动保存');

  await input.fill('第一项\n第二项\n第三项');
  await selectRange(0, 8);
  await page.getByRole('button', { name: '有序列表', exact: true }).click();
  assert.equal(await input.inputValue(), '1. 第一项\n2. 第二项\n第三项');
  await selectRange(0, 6);
  await page.getByRole('button', { name: '二级标题', exact: true }).click();
  assert.ok((await input.inputValue()).startsWith('## 1. 第一项'));
  await selectRange((await input.inputValue()).length, (await input.inputValue()).length);
  await page.getByRole('button', { name: '插入表格', exact: true }).click();
  assert.ok((await input.inputValue()).includes('| 项目 | 说明 |'));
  passed('标题、列表和表格按当前选区插入，后续未选择的正文保留');

  await input.fill('已有业务记录😀');
  await selectRange(0, 6);
  await page.getByRole('button', { name: '追加写作结构', exact: true }).click();
  let current = await input.inputValue();
  assert.ok(current.startsWith('已有业务记录😀\n\n## 会议主题'));
  const structure = page.locator('.ant-select').filter({ has: page.getByRole('combobox', { name: '写作结构', exact: true }) });
  await structure.click();
  await page.locator('.ant-select-dropdown:visible').getByText('项目计划', { exact: true }).click();
  await page.getByRole('button', { name: '追加写作结构', exact: true }).click();
  assert.ok((await input.inputValue()).startsWith(current));
  assert.ok((await input.inputValue()).includes('## 项目目标'));
  await structure.click();
  await page.locator('.ant-select-dropdown:visible').getByText('决策记录', { exact: true }).click();
  await page.getByRole('button', { name: '追加写作结构', exact: true }).click();
  assert.ok((await input.inputValue()).includes('## 决策依据'));
  await saved(await input.inputValue());
  passed('会议纪要、项目计划和决策记录结构追加到正文末尾，原内容及选区内容完整保留');

  const markdown = '# 周报排版\n\n正文 **重点** 与 *斜体*。\n\n- [ ] 待办事项\n\n> 引用原文\n\n| 项目 | 结果 |\n| --- | --- |\n| 中文😀 | 已记录 |\n\n```html\n<script>示例文字</script>\n```\n\n[安全链接](https://example.com/docs)\n\n[危险链接](javascript:window.noteInjected=1)\n\n![图片说明](https://preview-test.invalid/pixel.png)\n\n<script>window.noteInjected=1</script>\n<img src="https://preview-test.invalid/html.png" onerror="window.noteInjected=1">';
  await input.fill(markdown);
  await page.getByText('双栏', { exact: true }).click();
  await preview.getByRole('heading', { name: '周报排版', exact: true }).waitFor();
  assert.equal(await preview.locator('strong').textContent(), '重点');
  assert.equal(await preview.locator('table').count(), 1);
  assert.ok(await preview.getByRole('checkbox').isDisabled());
  const safe = preview.getByRole('link', { name: '安全链接', exact: true });
  assert.equal(await safe.getAttribute('rel'), 'noopener noreferrer');
  assert.equal(await safe.getAttribute('referrerpolicy'), 'no-referrer');
  assert.equal(await preview.getByRole('link', { name: '危险链接', exact: true }).count(), 0);
  assert.equal(await preview.locator('img,script,iframe,object,embed').count(), 0);
  assert.equal(await page.evaluate(() => window.noteInjected), undefined);
  assert.deepEqual(external, []);
  await saved(markdown);
  passed('GFM表格、待办和代码正常预览，HTML按文本显示，危险链接无跳转，外部图片未加载');

  await page.getByText('预览', { exact: true }).first().click();
  assert.equal(await input.count(), 0);
  await preview.waitFor();
  await page.getByText('编辑', { exact: true }).click();
  assert.equal(await input.inputValue(), markdown);
  const downloadEvent = page.waitForEvent('download');
  await page.getByRole('button', { name: '导出Markdown', exact: true }).click();
  const download = await downloadEvent;
  assert.equal(fs.readFileSync(await download.path(), 'utf8'), '# 笔记编辑验证\n\n' + markdown + '\n');
  passed('编辑、预览和双栏切换保留完整原始Markdown，受控导出内容与已保存正文一致');

  await input.evaluate(element => element.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true })));
  await input.fill('中文输入尚未确认');
  await page.getByText('正在输入，完成后自动保存', { exact: true }).waitFor();
  assert.ok(await page.getByRole('button', { name: '保存笔记', exact: true }).isDisabled());
  await page.waitForTimeout(1900);
  assert.equal((await get(owner, `/api/notes/${note}`)).content, markdown);
  await input.evaluate(element => element.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true, data: '中文输入尚未确认' })));
  await saved('中文输入尚未确认');
  passed('composition输入事件期间暂停自动保存和格式命令，确认输入后保存最终中文内容');

  let releaseResponse, signalCommitted;
  const responseGate = new Promise(resolve => { releaseResponse = resolve; });
  const committed = new Promise(resolve => { signalCommitted = resolve; });
  let intercepted = false;
  const delayed = async route => {
    if (route.request().method() === 'PUT' && !intercepted) {
      intercepted = true;
      const response = await route.fetch();
      assert.equal(response.status(), 200);
      signalCommitted();
      await responseGate;
      await route.fulfill({ response });
    } else await route.continue();
  };
  await page.route(`**/api/notes/${note}`, delayed);
  await input.fill('慢保存期间继续写作');
  await committed;
  await selectRange(0, 3);
  await page.getByRole('button', { name: '加粗', exact: true }).click();
  const latestDraft = await input.inputValue();
  releaseResponse();
  await saved(latestDraft);
  await page.unroute(`**/api/notes/${note}`, delayed);
  assert.equal(await input.inputValue(), latestDraft);
  passed('保存响应延迟期间继续排版，旧响应保留最新草稿并再次自动保存');

  const remote = await get(owner, `/api/notes/${note}`);
  await change(owner, 'put', `/api/notes/${note}`, { title: remote.title, content: '服务器另一窗口的新版本', version: remote.version });
  await input.fill('当前窗口保留的冲突草稿😀');
  await page.getByText('当前编辑内容已保留。可导出草稿后，加载服务器上的最新版本。', { exact: true }).waitFor();
  assert.equal((await get(owner, `/api/notes/${note}`)).content, '服务器另一窗口的新版本');
  await page.getByText('双栏', { exact: true }).click();
  await preview.getByText('当前窗口保留的冲突草稿😀', { exact: true }).waitFor();
  const draftDownload = page.waitForEvent('download');
  await page.getByRole('button', { name: '导出当前草稿', exact: true }).click();
  assert.equal(fs.readFileSync(await (await draftDownload).path(), 'utf8'), '当前窗口保留的冲突草稿😀');
  await page.getByRole('button', { name: '加载服务器版本', exact: true }).click();
  await page.locator('.ant-popover:visible').getByRole('button', { name: /^确\s*[定认]$/ }).click();
  await until(async () => (await input.inputValue()) === '服务器另一窗口的新版本', 'conflict resolved');
  passed('多窗口版本冲突保留本地Markdown及预览，支持导出草稿和显式加载服务器版本');

  await page.getByText('编辑', { exact: true }).click();
  const boundary = '界'.repeat(100000);
  await input.fill(boundary);
  await saved(boundary);
  await page.getByRole('button', { name: '追加写作结构', exact: true }).click();
  await page.getByText('正文已达到长度上限，请缩短内容后再插入', { exact: true }).waitFor();
  assert.equal(await input.inputValue(), boundary);
  assert.equal((await get(owner, `/api/notes/${note}`)).content, boundary);
  passed('10万长度边界允许保存，超限插入保留完整原稿且不提交截断内容');

  await input.fill(markdown); await saved(markdown);
  await page.getByText('双栏', { exact: true }).click();
  await preview.getByRole('heading', { name: '周报排版', exact: true }).waitFor();
  const failure = route => route.request().method() === 'GET'
    ? route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"fixture unavailable"}' })
    : route.continue();
  await page.route(`**/api/notes/${note}`, failure);
  await page.getByText('笔记当前不可用，正文和历史已隐藏', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await preview.count(), 0);
  assert.equal(await input.count(), 0);
  await page.unroute(`**/api/notes/${note}`, failure);
  await page.getByRole('button', { name: '重试笔记', exact: true }).click();
  await input.waitFor();
  await page.getByText('双栏', { exact: true }).click();
  await preview.getByRole('heading', { name: '周报排版', exact: true }).waitFor();
  passed('笔记读取故障时清除编辑器及排版预览，重新核对权限后恢复');

  await until(async () => (await page.locator('.ant-message-notice').count()) === 0, 'messages settled');
  assert.ok(await page.getByRole('radio', { name: '双栏', exact: true }).isChecked());
  await until(async () => (await page.locator('.ant-segmented-thumb').count()) === 0, 'view selection animation settled');
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.screenshot({ path: path.join(root, 'docs/evidence/note-writing-desktop.png'), fullPage: true });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.locator('.note-markdown-editor').screenshot({ path: path.join(root, 'docs/evidence/note-writing-mobile.png') });
  passed('桌面双栏与390px堆叠布局可编辑和预览，表格局部滚动且页面无横向溢出');

  assert.equal((await editor.context.get(`/api/notes/${note}`)).status(), 404);
  assert.equal((await editor.context.put(`/api/notes/${note}`, { headers: editor.headers, data: { title: '越权', content: '越权', version: 0 } })).status(), 404);
  assert.equal((await owner.context.put(`/api/notes/${note}`, { data: { title: '缺少令牌', content: '正文', version: 0 } })).status(), 403);
  const source = await upload(editor, owner, library, '安全派生来源');
  const conversation = await (await change(owner, 'post', '/api/conversations', { libraryId: library, title: '编辑器来源约束' })).json();
  const detail = await (await change(owner, 'post', `/api/conversations/${conversation.id}/turns`, { version: 0, requestId: crypto.randomUUID(), question: '安全派生' })).json();
  const derived = await (await change(owner, 'post', `/api/conversations/${conversation.id}/turns/${detail.turns[0].id}/note`, { version: 1 })).json();
  await page.locator('.note-item').filter({ hasText: '安全派生' }).click();
  await input.waitFor();
  await input.fill('# 来源敏感预览\n\n来源持续授权正文');
  await until(async () => (await get(owner, `/api/notes/${derived.id}`)).content.includes('来源持续授权正文'), 'derived note saved');
  await page.getByText('双栏', { exact: true }).click();
  await preview.getByRole('heading', { name: '来源敏感预览', exact: true }).waitFor();
  const sourceDocument = await get(owner, `/api/documents/${source}`);
  await change(owner, 'put', `/api/documents/${source}/access`, { version: sourceDocument.version, restricted: true, userIds: [editorId] });
  await page.getByText('笔记当前不可用，正文和历史已隐藏', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await preview.count(), 0);
  assert.equal(await input.count(), 0);
  assert.equal((await owner.context.get(`/api/notes/${derived.id}/export?version=1`)).status(), 404);
  assert.deepEqual(errors, []); assert.deepEqual(external, []);
  passed('笔记与写入接口保持本人及CSRF约束，派生来源撤权后编辑正文和预览同时受限');
  report('note-writing');
}
run(main, 'note-writing');
