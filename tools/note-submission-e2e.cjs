const { fs, path, root, config, assert, password, login, get, change, until, setup, upload, openUi, passed, report, run } = require('./governance-e2e-support.cjs');

async function choose(page, label, option) {
  const input = page.getByRole('combobox', { name: label, exact: true });
  await page.locator('.ant-select').filter({ has: input }).click();
  await page.locator('.ant-select-dropdown:visible').getByText(option, { exact: true }).click();
  if (await input.getAttribute('aria-expanded') === 'true') await input.press('Escape');
}

async function reviewerUi(page, username) {
  await page.goto('http://127.0.0.1:5174');
  await page.getByLabel('账号', { exact: true }).fill(username);
  await page.getByLabel('密码', { exact: true }).fill(password);
  await page.getByRole('button', { name: /^登\s*录$/ }).click();
  await page.getByRole('button', { name: '知识库', exact: true }).click();
  await page.locator('.library-card').filter({ hasText: '笔记沉淀库' }).click();
}

async function settledDrawer(drawer, width, height) {
  let samples = 0;
  await until(async () => {
    const boxes = await Promise.all([drawer, drawer.locator('.ant-drawer-title'), drawer.locator('.ant-drawer-close')].map(element => element.boundingBox()));
    const fits = boxes.every(box => box && box.x >= -.5 && box.y >= -.5 && box.x + box.width <= width + .5 && box.y + box.height <= height + .5)
      && boxes[0].width >= Math.min(560, width) - 1;
    samples = fits ? samples + 1 : 0;
    return samples >= 3;
  }, 'submission drawer fits viewport');
}

async function main() {
  const { owner, editor, editorId, editorName, library } = await setup('submission');
  const source = await upload(editor, owner, library, '差旅原始制度');
  await until(async () => (await get(owner, `/api/documents/${source}`)).parseState === 'READY', 'source ready');
  const target = (await (await change(owner, 'post', '/api/libraries', { name: '笔记沉淀库', description: '提交审核专项' })).json()).id;
  await change(owner, 'put', `/api/libraries/${target}/members`, { userId: editorId, role: 'REVIEWER', canDownload: true });
  const manual = (await (await change(owner, 'post', '/api/notes', { title: '可审核的手工笔记', content: '手工知识正文与表格\n|项目|内容|', version: 0 })).json()).id;
  const chat = await (await change(owner, 'post', '/api/conversations', { libraryId: library, title: '差旅转存' })).json();
  const detail = await (await change(owner, 'post', `/api/conversations/${chat.id}/turns`, { version: 0, requestId: crypto.randomUUID(), question: '差旅' })).json();
  const derived = await (await change(owner, 'post', `/api/conversations/${chat.id}/turns/${detail.turns[0].id}/note`, { version: 1 })).json();
  await change(owner, 'put', `/api/notes/${derived.id}`, { title: '派生笔记入库', content: '派生入库秘密正文', version: 0 });
  const page = await openUi();
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('button', { name: '我的笔记', exact: true }).click();
  await page.locator('.note-item').filter({ hasText: '可审核的手工笔记' }).click();
  await page.getByRole('button', { name: '提交到知识库', exact: true }).click();
  const submitDrawer = page.getByRole('dialog', { name: '提交笔记到知识库', exact: true });
  await choose(page, '笔记提交目标知识库', '笔记沉淀库');
  await submitDrawer.getByRole('button', { name: '保存并提交审核', exact: true }).click();
  let manualSubmission;
  await until(async () => { manualSubmission = (await get(owner, `/api/notes/${manual}/submissions`))[0]; return !!manualSubmission; }, 'manual submission');
  assert.equal(manualSubmission.status, 'PENDING');
  await submitDrawer.getByRole('button', { name: '查看审核资料', exact: true }).waitFor();
  await submitDrawer.getByRole('button', { name: '保存并提交审核', exact: true }).click();
  await until(async () => await submitDrawer.getByRole('button', { name: '保存并提交审核', exact: true }).isEnabled(), 'duplicate request settled');
  assert.equal((await get(owner, `/api/notes/${manual}/submissions`)).length, 1);
  assert.equal((await owner.context.post(`/api/documents/${manualSubmission.documentId}/transition`, { headers: owner.headers, data: { version: 1, action: 'approve' } })).status(), 403);
  passed('页面提交手工笔记形成待审核快照，重复提交幂等，提交人无法自行批准');
  await submitDrawer.locator('.ant-drawer-close').click();

  const reviewPage = await page.context().browser().newPage({ viewport: { width: 1440, height: 1000 } });
  reviewPage.on('pageerror', error => errors.push(error.message));
  await reviewerUi(reviewPage, editorName);
  await reviewPage.getByRole('button', { name: '可审核的手工笔记', exact: true }).click();
  const readerDrawer = reviewPage.getByRole('dialog', { name: '阅读资料', exact: true });
  await readerDrawer.getByText('个人笔记入库', { exact: true }).waitFor();
  await readerDrawer.getByRole('button', { name: '退回草稿', exact: true }).click();
  await until(async () => (await get(owner, `/api/documents/${manualSubmission.documentId}`)).status === 'DRAFT', 'rejected');
  await change(owner, 'post', `/api/documents/${manualSubmission.documentId}/transition`, { version: 2, action: 'submit' });
  await readerDrawer.getByRole('button', { name: '批准发布', exact: true }).click();
  await until(async () => (await get(owner, `/api/documents/${manualSubmission.documentId}`)).status === 'PUBLISHED', 'approved');
  passed('另一账号在真实审核页面退回、重新审核及批准发布，入库资料保留系统来源说明');
  await change(owner, 'put', `/api/notes/${manual}`, { title: '个人已改名', content: '个人后续私有修改', version: 0 });
  assert.ok((await get(editor, `/api/documents/${manualSubmission.documentId}`)).content.includes('手工知识正文'));
  assert.ok(!(await get(editor, `/api/documents/${manualSubmission.documentId}`)).content.includes('个人后续私有修改'));
  passed('私有笔记后续编辑不改变已送审和已发布的资料快照');
  await readerDrawer.locator('.ant-drawer-close').click();

  await page.locator('.note-item').filter({ hasText: '派生笔记入库' }).click();
  await page.getByRole('button', { name: '提交到知识库', exact: true }).click();
  await submitDrawer.getByText('入库后继续绑定来源权限', { exact: true }).waitFor();
  await choose(page, '笔记提交目标知识库', '笔记沉淀库');
  await submitDrawer.getByRole('button', { name: '保存并提交审核', exact: true }).click();
  let derivedSubmission;
  await until(async () => { derivedSubmission = (await get(owner, `/api/notes/${derived.id}/submissions`))[0]; return !!derivedSubmission; }, 'derived submission');
  await submitDrawer.getByRole('button', { name: '查看审核资料', exact: true }).waitFor();
  const unavailable = route => route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"fixture unavailable"}' });
  await page.route(`**/api/notes/${derived.id}/submissions`, unavailable);
  await submitDrawer.getByText('入库记录当前不可用', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await submitDrawer.getByRole('button', { name: '查看审核资料', exact: true }).count(), 0);
  await page.unroute(`**/api/notes/${derived.id}/submissions`, unavailable);
  await submitDrawer.getByRole('button', { name: '重试入库记录', exact: true }).click();
  await submitDrawer.getByRole('button', { name: '查看审核资料', exact: true }).waitFor();
  passed('入库记录读取失败时隐藏旧记录，用户重试后恢复当前授权状态');
  await until(async () => await page.locator('.ant-message-notice').count() === 0, 'submission messages settled');
  await settledDrawer(submitDrawer, 1440, 1000);
  await page.screenshot({ path: path.join(root, 'docs/evidence/note-submission-desktop.png') });
  await page.setViewportSize({ width: 390, height: 844 });
  await submitDrawer.getByRole('button', { name: '查看审核资料', exact: true }).scrollIntoViewIfNeeded();
  await page.evaluate(async () => { await document.fonts.ready; await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))); });
  await settledDrawer(submitDrawer, 390, 844);
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, 'docs/evidence/note-submission-mobile.png') });
  passed('问答笔记提交页展示来源绑定规则与入库记录，桌面及390px无横向溢出');
  await submitDrawer.locator('.ant-drawer-close').click();
  await reviewPage.reload();
  await reviewerUiExisting(reviewPage);
  await reviewPage.getByRole('button', { name: '派生笔记入库', exact: true }).click();
  await readerDrawer.getByText('问答笔记入库 · 模拟回答', { exact: true }).waitFor();
  await readerDrawer.getByRole('button', { name: '差旅原始制度', exact: true }).waitFor();
  await readerDrawer.getByRole('button', { name: '批准发布', exact: true }).click();
  await until(async () => (await get(owner, `/api/documents/${derivedSubmission.documentId}`)).status === 'PUBLISHED', 'derived approved');
  passed('派生笔记进入独立审核并保留系统模拟标记、原资料入口与引用版本');

  const noSourceName = 'qa_submission_target_only';
  await change(owner, 'post', '/api/admin/users', { username: noSourceName, displayName: '仅目标库审核者', password });
  const noSourceId = (await get(owner, '/api/admin/users')).find(user => user.username === noSourceName).id;
  await change(owner, 'put', `/api/libraries/${target}/members`, { userId: noSourceId, role: 'REVIEWER', canDownload: true });
  const targetOnly = await login(noSourceName, password);
  assert.equal((await targetOnly.context.get(`/api/documents/${derivedSubmission.documentId}`)).status(), 404);
  assert.ok((await get(targetOnly, `/api/libraries/${target}/documents`)).every(doc => doc.id !== derivedSubmission.documentId));
  assert.equal((await get(targetOnly, `/api/search/fulltext?q=${encodeURIComponent('派生入库秘密')}&mode=exact&libraryId=${target}`)).total, 0);
  passed('仅有目标库审核权的账号无法读取、列表枚举或搜索到缺少来源权限的派生资料');

  await change(editor, 'put', `/api/search/favorites/${derivedSubmission.documentId}`);
  const searchPage = await page.context().browser().newPage({ viewport: { width: 1440, height: 1000 } });
  searchPage.on('pageerror', error => errors.push(error.message));
  await reviewerUi(searchPage, editorName);
  await searchPage.getByRole('button', { name: '搜索资料', exact: true }).click();
  const searchInput = searchPage.getByPlaceholder('输入文档标题或正文关键词');
  await searchInput.fill('派生入库秘密');
  await searchInput.press('Enter');
  await searchPage.getByRole('button', { name: '派生笔记入库', exact: true }).waitFor();
  await change(owner, 'delete', `/api/libraries/${library}/members/${editorId}`);
  await until(async () => await reviewPage.getByRole('dialog', { name: '阅读资料', exact: true }).count() === 0, 'reader cleared after revoke');
  await until(async () => await searchPage.getByRole('button', { name: '派生笔记入库', exact: true }).count() === 0, 'old search result cleared after revoke');
  for (const suffix of ['', '/versions', '/note-origin'])
    assert.equal((await editor.context.get(`/api/documents/${derivedSubmission.documentId}${suffix}`)).status(), 404);
  const download = await editor.context.post(`/api/documents/${derivedSubmission.documentId}/download`, { headers: editor.headers });
  assert.equal(download.status(), 404);
  assert.ok((await get(editor, '/api/search/favorites')).every(item => item.documentId !== derivedSubmission.documentId));
  assert.equal((await get(editor, `/api/search/fulltext?q=${encodeURIComponent('派生入库秘密')}&mode=exact&libraryId=${target}`)).total, 0);
  passed('来源库撤权后阅读页自动清屏，资料、历史、来源、下载、收藏和搜索同时受限');
  await change(owner, 'put', `/api/libraries/${library}/members`, { userId: editorId, role: 'EDITOR', canDownload: true });
  assert.equal((await editor.context.get(`/api/documents/${derivedSubmission.documentId}`)).status(), 200);
  passed('来源库权限恢复且引用版本一致时可重新访问已发布资料');
  await change(owner, 'delete', `/api/notes/${derived.id}?version=1`);
  assert.equal((await get(editor, `/api/documents/${derivedSubmission.documentId}/note-origin`)).sourceBound, true);
  const current = await get(owner, `/api/documents/${source}`);
  await change(owner, 'put', `/api/documents/${source}/access`, { version: current.version, restricted: true, userIds: [editorId] });
  assert.equal((await owner.context.get(`/api/documents/${derivedSubmission.documentId}`)).status(), 404);
  assert.equal((await editor.context.get(`/api/documents/${derivedSubmission.documentId}`)).status(), 404);
  passed('删除原私有笔记后来源约束仍保留，来源ACL/版本改变使派生资料受限');
  assert.deepEqual(errors, []);
  fs.writeFileSync(path.join(root, '.local/note-submission-fixture.json'), JSON.stringify({ schema: 'zhixu_security_test', ownerName: 'admin', ownerPassword: config['knowledge.bootstrap.password'], manualDocument: manualSubmission.documentId, derivedDocument: derivedSubmission.documentId, manualNote: manual, target, source, manualSnapshot: await get(owner, `/api/documents/${manualSubmission.documentId}`) }));
  report('note-submission', { date: '2026-11-15', recordedAt: new Date().toISOString() });
}

async function reviewerUiExisting(page) {
  await page.getByRole('button', { name: '知识库', exact: true }).click();
  await page.locator('.library-card').filter({ hasText: '笔记沉淀库' }).click();
}

run(main, 'note-submission');
