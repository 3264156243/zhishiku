const assert = require('node:assert/strict');

module.exports = async function verifyComments(selected, ctx) {
  const { admin, editor, member, unshared, call, openAs, button, pass, screenshot, doc, lib, bookmark, title } = ctx;
  const route = doc + '/comments';
  const comment = '请核对合成资料中的版本说明。';
  await call(admin, 'put', lib + '/members', { userId: member.user.id, role: 'READER', canDownload: false });

  async function composer() {
    const page = await openAs(editor, bookmark, 390);
    await button(page, '资料评论').click();
    const panel = page.getByRole('dialog', { name: '资料讨论', exact: true });
    await panel.waitFor();
    return { page, panel };
  }

  async function notice(page) {
    await page.getByRole('button', { name: /^通知/ }).click();
    const list = page.getByRole('dialog', { name: '通知', exact: true });
    const item = list.locator('article').filter({ hasText: '有人在评论中提及你' });
    await item.waitFor();
    assert(!(await item.innerText()).includes(title));
    assert(!(await item.innerText()).includes(comment));
    return { list, item };
  }

  if (selected === '053-01') {
    const { page, panel } = await composer();
    await panel.getByRole('textbox', { name: '评论内容', exact: true }).fill(comment);
    await panel.locator('summary').click();
    await panel.getByRole('textbox', { name: '提及企业账号', exact: true }).fill(member.username);
    await button(panel, '发表评论').click();
    await panel.getByText(comment, { exact: true }).waitFor();
    await screenshot(page, 'employee-comment-mobile');
    const saved = (await call(member, 'get', route)).items.find(row => row.body === comment);
    assert.equal(saved.author, editor.username);
    assert.equal(saved.displayName, editor.user.displayName);
    assert(Number.isFinite(Date.parse(saved.createdAt)));
    const reader = await openAs(member, '/workspace');
    const { item } = await notice(reader);
    await button(item, '查看').click();
    const discussion = reader.getByRole('dialog', { name: '资料讨论', exact: true });
    const highlighted = discussion.locator('article').filter({ hasText: '通知关联的评论' });
    await highlighted.getByText(comment, { exact: true }).waitFor();
    assert.equal(await highlighted.locator('time').getAttribute('datetime'), saved.createdAt);
    assert((await highlighted.innerText()).includes(editor.user.displayName));
    await screenshot(reader, 'mention-comment-location');
    pass('员工端发表并提及有权成员，通知只显示通用提示，点击定位到对应评论并核对作者和时间');
    return;
  }

  if (selected === '053-02') {
    const literal = '<script type="application/json">"合成格式示例"</script>';
    await call(editor, 'post', route, { body: literal, mentions: [unshared.username] }, 400);
    assert.equal((await call(member, 'get', route)).items.length, 0);
    assert.equal((await call(unshared, 'get', '/comment-mentions')).items.length, 0);
    await call(unshared, 'get', route, undefined, 404);
    const { panel } = await composer();
    await panel.getByRole('textbox', { name: '评论内容', exact: true }).fill(literal);
    await button(panel, '发表评论').click();
    await panel.getByText(literal, { exact: true }).waitFor();
    assert.equal(await panel.locator('article script').count(), 0);
    assert.equal((await call(unshared, 'get', '/comment-mentions')).items.length, 0);
    pass('包含标签的评论显示为原样纯文本，提及无权账号的请求不创建评论或通知');
    return;
  }

  const { id } = await call(editor, 'post', route, { body: comment, mentions: [member.username] }, 201);
  const inbox = (await call(member, 'get', '/comment-mentions')).items;
  assert.equal(inbox.length, 1);
  const target = '/comment-mentions/' + inbox[0].id + '/target';
  assert.deepEqual(await call(member, 'get', target), { documentId: ctx.id, commentId: id });
  const page = await openAs(member, '/workspace', 390);
  const { list, item } = await notice(page);
  await call(admin, 'delete', lib + '/members/' + member.user.id);
  await call(member, 'get', target, undefined, 404);
  await call(member, 'get', route + '/' + id, undefined, 404);
  await button(item, '查看').click();
  await list.getByRole('alert').waitFor();
  assert.equal(await page.getByRole('dialog', { name: '原文阅读', exact: true }).count(), 0);
  assert(!(await list.innerText()).includes(title));
  assert(!(await list.innerText()).includes(comment));
  assert.deepEqual((await call(member, 'get', '/comment-mentions')).items, inbox);
  await screenshot(page, 'notice-after-revocation');
  pass('资料撤权后已收到的通知仍仅包含最小字段，点击无法再取得原文及评论，页面显示访问失败');
};
