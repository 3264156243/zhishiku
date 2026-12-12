// Run via department-sharing-acceptance-e2e.cjs with 055-01, 055-02 or 055-03.
const assert = require('node:assert/strict');

async function acquire(ctx, actor) {
  const grant = await ctx.call(actor, 'post', ctx.doc + '/edit-lease', {});
  assert.equal(grant.holderId, actor.user.id);
  assert(grant.active && grant.mine && Number.isSafeInteger(grant.fence));
  assert.equal(typeof grant.token, 'string');
  ctx.secrets.push(grant.token);
  assert.equal(Date.parse(grant.expiresAt) - Date.parse(grant.serverTime), 300_000);
  return grant;
}

function proof(grant) {
  return { token: grant.token, fence: grant.fence };
}

async function upload(ctx, actor, grant, version, text, status) {
  const response = await actor.http.post('/api' + ctx.doc + '/versions', {
    headers: { ...actor.csrf, 'X-Edit-Lease': grant.token, 'X-Edit-Fence': String(grant.fence) },
    multipart: {
      currentVersion: String(version), note: '并发编辑验收',
      file: { name: '协作修订.txt', mimeType: 'text/plain', buffer: Buffer.from(text) },
    },
  });
  assert.equal(response.status(), status, 'Revision upload returned the expected status');
  if (status === 200) return (await response.json()).number;
}

async function expired(ctx) {
  const { editor, admin, member, call, doc, bookmark, title, body, openAs, screenshot, pass, delay } = ctx;
  const endpoint = doc + '/edit-lease';
  const versions = doc + '/versions';
  const original = await call(member, 'get', doc);
  const windowA = await openAs(editor, bookmark);
  await windowA.getByRole('heading', { name: title, exact: true }).waitFor();
  const windowB = await openAs(member, bookmark);
  await windowB.locator('.source-text').waitFor();
  assert.equal((await windowB.locator('.source-text').textContent()).trim(), body);
  const browserActor = { ...editor, http: windowA.request };
  // Playwright's browser request context uses absolute routes, unlike the runner's API contexts.
  const response = await browserActor.http.post(ctx.ui + '/api' + endpoint, { headers: editor.csrf, data: {} });
  assert.equal(response.status(), 200);
  const old = await response.json();
  ctx.secrets.push(old.token);
  assert.equal(old.holderId, editor.user.id);
  assert.equal(Date.parse(old.expiresAt) - Date.parse(old.serverTime), 300_000);
  await windowA.context().close();
  const occupied = await call(member, 'get', endpoint);
  assert.equal(occupied.active, true);
  assert.equal(occupied.holderId, editor.user.id);
  assert.equal(occupied.fence, old.fence);
  assert.equal(occupied.mine, false);
  assert.equal(occupied.token, undefined);
  await call(member, 'post', endpoint, {}, 409);
  await screenshot(windowB, 'reader-while-occupied');
  pass('两名编辑打开同一资料，甲所在浏览器上下文关闭且未释放租约，乙仍可阅读，提前接管返回 409');
  const remaining = Date.parse(old.expiresAt) - Date.parse(occupied.serverTime);
  assert(remaining > 0 && remaining <= 300_000);
  console.log('Waiting for the original five-minute lease to expire on the server');
  await delay(remaining + 350);
  const elapsed = await call(member, 'get', endpoint);
  assert(Date.parse(elapsed.serverTime) >= Date.parse(old.expiresAt));
  assert.equal(elapsed.active, false);
  assert.equal(elapsed.holderId, null);
  const next = await acquire(ctx, member);
  assert(next.fence > old.fence && next.token !== old.token);
  pass('服务器实际经过五分钟后旧租约失效，乙取得新令牌和更高的租约序号');
  await upload(ctx, editor, old, original.version, '过期编辑禁止写入', 409);
  for (const action of ['renew', 'release']) {
    await call(editor, 'post', endpoint + '/' + action, proof(old), 409);
  }
  const current = await call(member, 'get', endpoint);
  assert(current.active && current.mine && current.fence === next.fence);
  assert.equal((await call(member, 'get', versions)).length, 1);
  assert.equal((await call(member, 'get', doc)).version, original.version);
  assert.equal((await call(member, 'get', doc)).content.trim(), body);
  const saved = await upload(ctx, member, next, original.version, '乙接管后的有效修订', 200);
  assert.equal((await call(member, 'get', versions + '/' + saved)).content.trim(), '乙接管后的有效修订');
  const audit = await call(admin, 'get', '/admin/audit');
  assert.equal(audit.filter(row => row.action === 'DOCUMENT_EDIT_LEASE_ACQUIRED'
    && String(row.resourceId) === String(ctx.id)).length, 2);
  assert(!audit.some(row => row.action === 'DOCUMENT_EDIT_LEASE_RELEASED' && String(row.resourceId) === String(ctx.id)));
  pass('甲的旧凭证上传、续期和释放均返回 409，乙的租约有效，可保存新修订，审计仅有两次取得且无主动释放');
}

async function concurrent(ctx) {
  const { editor, member, admin, doc, bookmark, call, body, openAs, pass, button, screenshot } = ctx;
  const versions = doc + '/versions';
  const endpoint = doc + '/edit-lease';
  const original = await call(member, 'get', doc);
  const a = await openAs(editor, bookmark);
  const b = await openAs(member, bookmark);
  for (const page of [a, b]) {
    await page.locator('.source-text').waitFor();
    assert.equal((await page.locator('.source-text').textContent()).trim(), body);
  }
  const grant = await acquire(ctx, editor);
  const revised = '甲已保存并发布的完整内容\n协作核对第二段';
  assert.equal(await upload(ctx, editor, grant, original.version, revised, 200), 2);
  for (const [actor, action] of [[editor, 'submit'], [admin, 'approve']]) {
    const { version } = (await call(editor, 'get', versions)).find(row => row.number === 2);
    await call(actor, 'post', versions + '/2/transition', { action, version });
  }
  const latest = await call(member, 'get', doc);
  assert(latest.version > original.version);
  assert.equal(latest.content.trim(), revised);
  pass('甲乙同时打开初版，甲取得五分钟编辑占用并保存 V2，另一人审核发布，乙可读取最新版本');
  if (ctx.selected === '055-01') {
    await b.reload();
    await b.locator('.source-text').filter({ hasText: revised }).waitFor();
    await screenshot(b, 'latest-reader');
    const state = await call(member, 'get', endpoint);
    assert(state.active && !state.mine && state.holderId === editor.user.id);
    assert.equal(state.token, undefined);
    const consolePage = await openAs(member, '/');
    await button(consolePage.getByRole('navigation', { name: '主导航' }), '知识库').click();
    await consolePage.getByRole('button', { name: new RegExp(ctx.name) }).click();
    await button(consolePage, ctx.title).click();
    await button(consolePage.getByRole('main', { name: '资料阅读器' }), '更多操作').click();
    await button(consolePage.getByRole('dialog', { name: '资料管理', exact: true }), '内容版本').click();
    const dialog = consolePage.getByRole('dialog', { name: '内容版本', exact: true });
    await dialog.getByText(state.holderName + '正在编辑', { exact: true }).waitFor();
    await dialog.getByRole('row').filter({ hasText: 'V2' }).getByText('当前', { exact: true }).waitFor();
    assert(await button(dialog, '开始编辑').isDisabled());
    await screenshot(consolePage, 'latest-occupied');
    pass('乙刷新原文可见完整新版，内容版本面板显示 V2 为当前版及甲正在编辑，开始编辑按钮不可用');
    const infoPage = await openAs(member, '/');
    await button(infoPage.getByRole('navigation', { name: '主导航' }), '知识库').click();
    await infoPage.getByRole('button', { name: new RegExp(ctx.name) }).click();
    await button(infoPage, ctx.title).click();
    await button(infoPage.getByRole('main', { name: '资料阅读器' }), '资料信息').click();
    await button(infoPage, '编辑资料信息').click();
    const form = infoPage.getByRole('dialog', { name: '编辑资料信息', exact: true });
    await form.getByText(state.holderName + '正在编辑', { exact: true }).waitFor();
    assert(await form.getByLabel('资料标题', { exact: true }).isDisabled());
    assert(await form.getByRole('button', { name: /^保\s*存$/ }).isDisabled());
    await screenshot(infoPage, 'metadata-occupied');
    await call(editor, 'post', endpoint + '/release', proof(grant), 204);
    await button(form, '刷新占用').click();
    await button(form, '开始编辑').click();
    await form.getByText('当前窗口正在编辑', { exact: true }).waitFor();
    assert(await form.getByLabel('资料标题', { exact: true }).isEnabled());
    await button(form, '结束编辑').click();
    await form.getByText('当前无人占用', { exact: true }).waitFor();
    assert.equal((await call(member, 'get', endpoint)).active, false);
    pass('资料信息表单与内容修订共用编辑占用，甲占用时乙无法修改或保存，释放后乙可取得并结束占用');
  } else {
    await call(editor, 'post', endpoint + '/release', proof(grant), 204);
    const next = await acquire(ctx, member);
    assert(next.fence > grant.fence);
    await upload(ctx, member, next, original.version, '旧版覆盖内容', 409);
    assert.equal((await call(member, 'get', doc)).version, latest.version);
    assert.equal((await call(member, 'get', doc)).content.trim(), revised);
    assert.equal((await call(member, 'get', versions + '/2')).content.trim(), revised);
    assert.equal((await call(member, 'get', versions + '/1')).content.trim(), body);
    await b.reload();
    await b.locator('.source-text').filter({ hasText: revised }).waitFor();
    await screenshot(b, 'stale-write-blocked');
    pass('甲释放后乙持有效新租约提交旧版本号仍返回 409，文档版本未前进，初版及甲的 V2 内容完整，乙刷新看到甲的正文');
  }
  assert.equal((await call(member, 'get', versions)).length, 2);
  const audit = await call(admin, 'get', '/admin/audit');
  for (const action of ['REVISION_CREATED', 'REVISION_APPROVE']) {
    assert.equal(audit.filter(row => row.action === action && String(row.resourceId) === String(ctx.id)).length, 1);
  }
  pass('仅两份内容版本，审计中仅一次创建修订和一次批准');
}

module.exports = async function runLeaseCase(ctx) {
  await ctx.call(ctx.admin, 'put', ctx.lib + '/members', {
    userId: ctx.member.user.id, role: 'EDITOR', canDownload: true,
  });
  if (ctx.selected === '055-03') return expired(ctx);
  if (['055-01', '055-02'].includes(ctx.selected)) return concurrent(ctx);
  throw new Error('Unexpected edit lease case');
};
