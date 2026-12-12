// Run with node tools/department-sharing-acceptance-e2e.cjs 054-01 (or 02 / 03).
const assert = require('node:assert/strict');

module.exports = async function runNotificationCase(ctx) {
  const { selected, admin, editor, member, unshared, lib, call, hit, openAs, button, pass, screenshot } = ctx;
  const inbox = '/workspace/signals';
  const readPath = key => '/workspace/notifications/' + encodeURIComponent(key) + '/read';
  const getSignals = actor => call(actor, 'get', inbox);

  async function submit(title) {
    const response = await editor.http.post('/api' + lib + '/documents', {
      headers: editor.csrf,
      multipart: {
        file: { name: title + '.txt', mimeType: 'text/plain', buffer: Buffer.from(title + '的合成材料', 'utf8') },
      },
    });
    assert.equal(response.status(), 200);
    const { id } = await response.json();
    const route = '/documents/' + id;
    const draft = await call(editor, 'get', route);
    assert.equal(draft.parseState, 'READY');
    await call(editor, 'post', route + '/transition', {
      action: 'submit', reviewerId: member.user.id, version: draft.version,
    });
    const pending = await call(member, 'get', route);
    assert.equal(pending.status, 'PENDING');
    return { id, route, title: pending.title, version: pending.version };
  }

  function review(signals, document) {
    const matches = signals.items.filter(item => item.kind === 'REVIEW' && item.documentId === document.id);
    assert.equal(matches.length, 1, 'One review notice for one pending document');
    assert.equal(matches[0].title, document.title);
    assert(matches[0].key);
    return matches[0];
  }

  async function openInbox(page) {
    await page.getByRole('button', { name: /^通知/ }).click();
    const dialog = page.getByRole('dialog', { name: '通知', exact: true });
    await dialog.waitFor();
    return dialog;
  }

  const article = (dialog, document) => dialog.locator('.notice-row').filter({ hasText: document.title });

  async function singleRow(dialog, document, status) {
    const row = article(dialog, document);
    await row.getByText(status, { exact: true }).waitFor();
    assert.equal(await row.count(), 1);
    return row;
  }

  async function fetchSignalsFromPage(page, trigger, cursor = null) {
    const [response] = await Promise.all([
      page.waitForResponse(response => {
        const url = new URL(response.url());
        return url.pathname === '/api' + inbox && url.searchParams.get('cursor') === cursor &&
          response.request().method() === 'GET' && response.status() === 200;
      }),
      trigger(),
    ]);
    return response.json();
  }

  await call(admin, 'put', lib + '/members', { userId: member.user.id, role: 'REVIEWER', canDownload: false });
  const first = await submit('出差审批材料');
  const initial = await getSignals(member);
  const notice = review(initial, first);
  assert.equal(initial.incoming, 1);
  assert.equal(notice.read, false);
  const page = await openAs(member, '/workspace', selected === '054-03' ? 390 : 1440);
  const dialog = await openInbox(page);
  const row = await singleRow(dialog, first, '未读');
  const refresh = () => fetchSignalsFromPage(page, () => button(dialog, '刷新通知').click());

  if (selected === '054-01') {
    await button(row, '标为已读').click();
    await singleRow(dialog, first, '已读');
    await call(member, 'post', readPath(notice.key), undefined, 204);
    const saved = await getSignals(member);
    assert.equal(review(saved, first).read, true);
    assert.equal(saved.incoming, 1);
    await button(dialog, '未读').click();
    await article(dialog, first).waitFor({ state: 'detached' });
    await button(dialog, '待办').click();
    await singleRow(dialog, first, '已读');
    await screenshot(page, 'read-and-still-pending');
    await page.reload();
    await openInbox(page);
    await singleRow(dialog, first, '已读');
    pass('指定审核人的待办可标为已读，重复确认和刷新后已读状态保留，未读筛选隐藏该项，待办仍可见');

    await call(member, 'post', first.route + '/transition', { action: 'approve', version: first.version });
    assert.equal((await call(editor, 'get', first.route)).status, 'PUBLISHED');
    const queue = await call(member, 'get', '/reviews?view=incoming');
    assert(!queue.items.some(item => item.documentId === first.id));
    const completed = await refresh();
    assert.equal(completed.incoming, 0);
    assert(!completed.items.some(item => item.key === notice.key));
    await article(dialog, first).waitFor({ state: 'detached' });
    await call(member, 'post', readPath(notice.key), undefined, 404);
    const audit = await call(admin, 'get', '/admin/audit');
    assert.equal(audit.filter(event => event.action === 'DOCUMENT_APPROVE' &&
      event.actor === member.username && event.resourceId === String(first.id)).length, 1);
    pass('审批通过后原文已发布，审核队列、通知面板与待办数同步移除该项，旧通知无法继续确认，审批审计仅一条');
    return;
  }

  if (selected === '054-02') {
    const otherInbox = await getSignals(unshared);
    assert(!JSON.stringify(otherInbox).includes(notice.key));
    assert(!JSON.stringify(otherInbox).includes(first.title));
    const rejected = await hit(unshared, 'post', readPath(notice.key));
    assert.equal(rejected.status(), 404);
    const responseText = await rejected.text();
    assert(!responseText.includes(first.title));
    assert(!responseText.includes(ctx.name));
    assert.deepEqual(review(await getSignals(member), first), notice);
    assert.equal(review(await refresh(), first).read, false);
    await singleRow(dialog, first, '未读');
    await button(row, '标为已读').waitFor();
    await screenshot(page, 'foreign-acknowledgement-rejected');
    pass('无权员工用自己的有效会话和防伪令牌提交他人的通知键，服务端返回 404，响应未暴露库名或标题，原接收人仍显示未读');
    return;
  }

  assert.equal(selected, '054-03');
  for (let delivery = 1; delivery <= 3; delivery++) {
    const repeated = await refresh();
    assert.equal(repeated.incoming, 1);
    assert.deepEqual(review(repeated, first), notice);
    await singleRow(dialog, first, '未读');
  }
  pass('在同一通知弹窗连续拉取三次真实审批事件，返回同一通知键，接口和页面均只有一条记录');

  await page.context().setOffline(true);
  await page.waitForFunction(() => !navigator.onLine);
  const second = await submit('断网期间新增的采购申请');
  const pending = await getSignals(member);
  assert.equal(pending.incoming, 2);
  const missed = review(pending, second);
  assert.notEqual(missed.key, notice.key);
  assert.equal(await article(dialog, second).count(), 0);
  const reconnected = await fetchSignalsFromPage(page, () => page.context().setOffline(false));
  assert.equal(reconnected.incoming, 2);
  assert.equal(review(reconnected, second).key, missed.key);
  assert.equal(review(reconnected, first).key, notice.key);
  await singleRow(dialog, second, '未读');
  await singleRow(dialog, first, '未读');
  assert.equal(await dialog.locator('.notice-row').count(), 2);
  const box = await dialog.boundingBox();
  assert(box && box.x >= 0 && box.x + box.width <= 391, 'Notification modal fits a 390px viewport');
  await screenshot(page, 'mobile-after-reconnect');
  pass('390px 员工端断网期间新增审批，恢复网络后自动补齐，原通知与新增通知各显示一次');

  const expected = [first, second];
  for (let index = 3; index <= 21; index++) {
    expected.push(await submit('项目材料第' + index + '份'));
  }
  const front = await refresh();
  assert.equal(front.incoming, 20);
  assert(front.nextCursor);
  const frontKeys = expected.slice(1).map(document => review(front, document).key);
  assert.equal(new Set(frontKeys).size, 20);
  assert(!frontKeys.includes(notice.key));
  await article(dialog, first).waitFor({ state: 'detached' });
  const next = () => fetchSignalsFromPage(page, () => button(dialog, '下一页').click(), front.nextCursor);
  const back = await next();
  assert.equal(back.incoming, 1);
  assert(!back.nextCursor);
  assert.deepEqual(review(back, first), notice);
  await singleRow(dialog, first, '未读');
  assert.equal(await dialog.locator('.notice-row').count(), 1);
  assert(await button(dialog, '下一页').isDisabled());
  await button(row, '标为已读').click();
  await singleRow(dialog, first, '已读');
  await screenshot(page, 'mobile-second-page-read');
  await button(dialog, '上一页').click();
  await singleRow(dialog, second, '未读');
  assert.equal(await dialog.locator('.notice-row').count(), 20);
  assert.equal(review(await next(), first).read, true);
  await singleRow(dialog, first, '已读');
  pass('21 份真实待审核资料分两页呈现，翻页无重复遗漏，末页禁止继续，第二页已读状态往返翻页后保持');
};
