const { fs, path, root, assert, setup, upload, get, change, openUi, until, passed: recordPassed, report, run } = require('./governance-e2e-support.cjs');

let completed = 0;
function passed(name) { recordPassed(name); console.log(`reader collaboration ${++completed}: ${name}`); }
async function main() {
  const { owner, editor, editorId, library } = await setup('reader_collaboration');
  const title = '协作与个人批注验证资料';
  const id = await upload(editor, owner, library, title);
  const route = `/api/documents/${id}`;
  const leaseRoute = route + '/edit-lease';
  const grant = await (await change(owner, 'post', leaseRoute, {})).json();
  const proof = { token: grant.token, fence: grant.fence };
  const headers = { ...owner.headers, 'X-Edit-Lease': grant.token, 'X-Edit-Fence': String(grant.fence) };
  const visible = await get(editor, leaseRoute);
  assert.equal(visible.active, true); assert.ok(!('token' in visible));
  assert.equal((await editor.context.post(leaseRoute, { headers: editor.headers, data: {} })).status(), 409);
  assert.equal((await owner.context.post(leaseRoute, { headers: owner.headers, data: {} })).status(), 409);
  passed('两成员与同账号多窗口争抢同一租约时仅持有窗口取得凭证，状态接口不返回令牌');
  const doc = await get(owner, route);
  const restore = route + '/versions/1/restore';
  assert.equal((await editor.context.post(restore, { headers: editor.headers, data: { currentVersion: doc.version } })).status(), 409);
  assert.equal((await owner.context.post(restore, { headers: owner.headers, data: { currentVersion: doc.version } })).status(), 409);
  const created = await owner.context.post(restore, { headers, data: { currentVersion: doc.version } });
  assert.equal(created.status(), 200);
  const revision = (await created.json()).number;
  assert.equal((await owner.context.put(`${route}/versions/${revision}/note`, { headers, data: { version: 0, note: '受占用保护的说明' } })).status(), 200);
  assert.equal((await owner.context.put(`${route}/versions/${revision}/note`, { headers, data: { version: 0, note: '不应覆盖' } })).status(), 409);
  passed('活跃租约阻止无凭证修订，持有者可恢复和保存，旧版本号不会覆盖已保存说明');
  await change(owner, 'post', leaseRoute + '/renew', proof);
  await change(owner, 'post', leaseRoute + '/release', proof);
  const other = await (await change(editor, 'post', leaseRoute, {})).json();
  assert.ok(other.fence > grant.fence);
  assert.equal((await owner.context.post(leaseRoute + '/renew', { headers: owner.headers, data: proof })).status(), 409);
  assert.equal((await owner.context.put(`${route}/versions/${revision}/note`, { headers, data: { version: 1, note: '旧围栏覆盖' } })).status(), 409);
  await change(editor, 'post', leaseRoute + '/release', { token: other.token, fence: other.fence });
  await change(owner, 'post', `${route}/versions/${revision}/transition`, { version: 1, action: 'cancel' });
  passed('续租、主动释放及后续围栏工作，旧持有者不能续租或提交；取消修订不被编辑锁阻塞');

  const quote = title + '正文';
  const personal = await (await change(editor, 'post', route + '/annotations', { contentRevision: 1, quote, page: 2, positionLabel: '个人位置提示', body: '私密批注隔离词项7788', color: 'BLUE' })).json();
  assert.equal((await owner.context.get(`${route}/annotations/${personal.id}`)).status(), 404);
  assert.equal((await get(owner, route + '/annotations')).items.length, 0);
  const search = await get(owner, `/api/search/fulltext?libraryId=${library}&q=${encodeURIComponent('私密批注隔离词项7788')}`);
  assert.equal(search.total, 0); assert.equal(search.items.length, 0);
  await change(editor, 'put', `${route}/annotations/${personal.id}`, { version: 0, body: '个人修改后内容', color: 'GREEN' });
  assert.equal((await editor.context.put(`${route}/annotations/${personal.id}`, { headers: editor.headers, data: { version: 0, body: '旧草稿', color: 'YELLOW' } })).status(), 409);
  assert.equal((await editor.context.delete(`${route}/annotations/${personal.id}?version=0`, { headers: editor.headers })).status(), 409);
  passed('个人批注按账号隔离且不进入库搜索，保存和删除检查版本，页码位置可持久化');

  const page = await openUi(); const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '搜索资料', exact: true }).click();
  await page.getByLabel('搜索关键词', { exact: true }).fill(title);
  await page.getByRole('region', { name: '资料搜索' }).getByRole('button', { name: '搜索', exact: true }).click();
  await page.locator('.search-result').getByRole('button', { name: title, exact: true }).click();
  const reader = page.getByRole('dialog', { name: '阅读资料', exact: true });
  await reader.locator('.source-text').waitFor();
  await reader.locator('.source-text').evaluate(element => {
    const range = document.createRange(); range.selectNodeContents(element);
    const selected = window.getSelection(); selected.removeAllRanges(); selected.addRange(range);
    element.dispatchEvent(new PointerEvent('pointerup', { bubbles: true }));
  });
  assert.equal(await page.getByRole('dialog', { name: '个人批注与高亮' }).count(), 0);
  await reader.getByRole('button', { name: '个人批注', exact: true }).click();
  const notes = page.getByRole('dialog', { name: '个人批注与高亮', exact: true });
  await until(async () => await notes.getByLabel('批注原文摘录', { exact: true }).inputValue() === quote, 'selected excerpt');
  await notes.getByLabel('个人批注内容', { exact: true }).fill('浏览器保存的本人批注 <script>不会执行</script>');
  await notes.getByRole('button', { name: '保存批注', exact: true }).click();
  await notes.getByText('浏览器保存的本人批注 <script>不会执行</script>', { exact: true }).waitFor();
  await notes.getByRole('button', { name: '定位原文', exact: true }).click();
  await notes.waitFor({ state: 'hidden' });
  await reader.getByText('已定位当前版本摘录。', { exact: true }).waitFor();
  assert.ok(await page.evaluate(() => CSS.highlights.has('knowledge-personal-annotation')));
  passed('选字不会打断阅读，点击批注带入摘录，保存后可定位并高亮原文，批注按纯文本显示');
  await reader.getByRole('button', { name: '个人批注', exact: true }).click();
  // The current selection is reused only when explicitly opening a fresh draft.
  if (await notes.getByRole('button', { name: '放弃草稿', exact: true }).isEnabled()) {
    await notes.getByRole('button', { name: '放弃草稿', exact: true }).click();
    const discard = page.getByRole('dialog', { name: '放弃未保存的个人批注？', exact: true });
    if (await discard.count()) await discard.getByRole('button', { name: '放弃修改', exact: true }).click();
  }
  await notes.getByRole('button', { name: '编辑批注', exact: true }).click();
  await notes.getByLabel('个人批注内容', { exact: true }).fill('尚未保存的私人草稿');
  await notes.locator('.ant-modal-close').click();
  const warning = page.getByRole('dialog', { name: '放弃未保存的个人批注？', exact: true });
  await warning.getByRole('button', { name: '继续编辑', exact: true }).click();
  await warning.waitFor({ state: 'hidden' });
  assert.equal(await notes.getByLabel('个人批注内容', { exact: true }).inputValue(), '尚未保存的私人草稿');
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await notes.evaluate(element => { element.closest('.ant-modal-wrap').scrollTop = 0; });
  await page.screenshot({ path: path.join(root, 'docs/evidence/reader-annotations-mobile.png'), fullPage: true });
  await notes.locator('.ant-modal-close').click();
  await page.getByRole('dialog', { name: '放弃未保存的个人批注？', exact: true }).getByRole('button', { name: '放弃修改', exact: true }).click();
  await notes.waitFor({ state: 'hidden' });
  passed('批注关闭确认保留草稿，390px表单可用且无全页横向溢出');

  await page.setViewportSize({ width: 1440, height: 1000 });
  await reader.getByRole('button', { name: '更多操作', exact: true }).click();
  await reader.getByRole('button', { name: '内容版本', exact: true }).click();
  const versions = page.getByRole('dialog', { name: '内容版本', exact: true });
  await versions.getByRole('button', { name: '开始编辑', exact: true }).click();
  await versions.getByText('当前窗口正在编辑', { exact: true }).waitFor();
  assert.equal((await editor.context.post(leaseRoute, { headers: editor.headers, data: {} })).status(), 409);
  await versions.getByLabel('修订说明', { exact: true }).fill('关闭前需要保留的修订说明');
  await versions.locator('.ant-modal-close').click();
  const leaseWarning = page.getByRole('dialog', { name: '放弃未保存的修订说明并结束编辑？', exact: true });
  await leaseWarning.getByRole('button', { name: '继续编辑', exact: true }).click();
  await leaseWarning.waitFor({ state: 'hidden' });
  assert.equal(await versions.getByLabel('修订说明', { exact: true }).inputValue(), '关闭前需要保留的修订说明');
  await page.screenshot({ path: path.join(root, 'docs/evidence/edit-lease-desktop.png'), fullPage: true });
  await versions.locator('.ant-modal-close').click();
  await page.getByRole('dialog', { name: '放弃未保存的修订说明并结束编辑？', exact: true }).getByRole('button', { name: '放弃并关闭', exact: true }).click();
  await versions.waitFor({ state: 'hidden' });
  await until(async () => !(await get(editor, leaseRoute)).active, 'lease released on close');
  passed('实际内容版本界面可开始编辑、阻止另一窗口争抢，关闭提示草稿并释放占用');

  // A later published revision leaves previous annotations attached to their original version.
  const current = await get(owner, route);
  const changed = await owner.context.post(route + '/versions', { headers: owner.headers, multipart: {
    currentVersion: String(current.version), note: '用于验证批注版本隔离',
    file: { name: title + '.txt', mimeType: 'text/plain', buffer: Buffer.from('新排版的新正文，与原摘录不同') },
  } });
  assert.equal(changed.status(), 200);
  const number = (await changed.json()).number;
  await change(owner, 'post', `${route}/versions/${number}/transition`, { version: 0, action: 'submit' });
  await change(owner, 'put', `/api/libraries/${library}/member-permissions`, { userId: editorId, permissions: ['READ', 'EDIT', 'REVIEW', 'DOWNLOAD'] });
  await change(editor, 'post', `${route}/versions/${number}/transition`, { version: 1, action: 'approve' });
  const oldNotes = (await get(owner, route + '/annotations')).items;
  assert.equal(oldNotes.length, 1); assert.equal(oldNotes[0].historical, true); assert.equal(oldNotes[0].contentRevision, 1);
  const ownEditor = (await get(editor, route + '/annotations')).items[0];
  assert.equal(ownEditor.historical, true); assert.equal(ownEditor.page, 2);
  passed('新版本发布后保留原批注版本和页码，并明确历史关联，未自动迁移到新段落');
  const mdTitle = 'Markdown批注定位切换';
  const mdUpload = await owner.context.post(`/api/libraries/${library}/documents`, { headers: owner.headers, multipart: { file: { name: mdTitle + '.md', mimeType: 'text/markdown', buffer: Buffer.from('# Markdown原件\n\n唯一格式化定位点 **原样保留**，切换查看方式后重新定位。') } } });
  assert.equal(mdUpload.status(), 200);
  const md = (await mdUpload.json()).id;
  await change(owner, 'post', `/api/documents/${md}/transition`, { version: 0, action: 'submit' });
  await change(editor, 'post', `/api/documents/${md}/transition`, { version: 1, action: 'approve' });
  await change(owner, 'post', `/api/documents/${md}/annotations`, { contentRevision: 1, quote: '唯一格式化定位点', positionLabel: '首段', body: '查看方式切换验证', color: 'BLUE' });
  await reader.locator('.ant-drawer-close').click();
  await reader.waitFor({ state: 'hidden' });
  await page.getByLabel('搜索关键词', { exact: true }).fill(mdTitle);
  await page.getByRole('region', { name: '资料搜索' }).getByRole('button', { name: '搜索', exact: true }).click();
  await page.locator('.search-result').getByRole('button', { name: mdTitle, exact: true }).click();
  await reader.getByRole('heading', { name: 'Markdown原件', exact: true }).waitFor();
  await reader.getByRole('button', { name: '个人批注', exact: true }).click();
  await notes.getByRole('button', { name: '定位原文', exact: true }).click();
  await notes.waitFor({ state: 'hidden' });
  await until(async () => await page.evaluate(() => CSS.highlights.has('knowledge-personal-annotation')), 'Markdown formatted highlight');
  await reader.getByText('Markdown 源码', { exact: true }).click();
  await until(async () => await page.evaluate(() => {
    const range = [...(CSS.highlights.get('knowledge-personal-annotation') ?? [])][0];
    return !!range?.startContainer.parentElement.closest('.source-text');
  }), 'Markdown source highlight recreated');
  passed('Markdown排版切换到源码后重新建立正文范围，高亮不残留于已销毁的旧DOM');
  await reader.getByRole('button', { name: '个人批注', exact: true }).click();
  await notes.getByRole('button', { name: '编辑批注', exact: true }).click();
  await notes.getByLabel('个人批注内容', { exact: true }).fill('分享跳转前保留的草稿');
  await page.evaluate(() => { location.hash = 'share=not-an-authorized-share-token'; });
  const shareWarning = page.getByRole('dialog', { name: '当前修改尚未保存，确定打开分享链接？', exact: true });
  await shareWarning.getByRole('button', { name: '继续编辑', exact: true }).click();
  await shareWarning.waitFor({ state: 'hidden' });
  assert.equal(await notes.getByLabel('个人批注内容', { exact: true }).inputValue(), '分享跳转前保留的草稿');
  assert.equal(await page.evaluate(() => location.hash), '');
  await notes.locator('.ant-modal-close').click();
  await page.getByRole('dialog', { name: '放弃未保存的个人批注？', exact: true }).getByRole('button', { name: '放弃修改', exact: true }).click();
  await notes.waitFor({ state: 'hidden' });
  passed('打开分享hash也会保护个人草稿，取消后恢复原地址且未卸载阅读内容');
  await change(owner, 'delete', `/api/libraries/${library}/members/${editorId}`);
  assert.equal((await editor.context.get(route + '/annotations')).status(), 404);
  assert.equal((await editor.context.get(`${route}/annotations/${personal.id}`)).status(), 404);
  assert.equal((await editor.context.get(leaseRoute)).status(), 404);
  passed('撤权后旧批注、原位置和编辑占用接口均重新鉴权，不暴露历史内容或占用者');
  assert.deepEqual(errors, []);
  report('reader-collaboration', { browserErrors: 0, businessScopes: ['REQ-044', 'REQ-055'] });
}
run(main, 'reader-collaboration');
