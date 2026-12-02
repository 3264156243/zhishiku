// Dev verification for writing-source propagation and read-only model administration.
const assert = require('node:assert/strict');

const modelStatus = '/admin/writing-model/status';
const protectedDocumentPayload = (saved, ctx) => [saved.title, ctx.proposed];

async function expectHidden(ctx, actor, method, route, sensitive, payload) {
  const response = await ctx.hit(actor, method, route, payload);
  assert.equal(response.status(), 404, method + ' ' + route);
  const text = await response.text();
  sensitive.forEach(marker => assert(!text.includes(marker), 'Protected derivative text leaked'));
}

function monthlyUsage(phase) {
  const started = phase === 'empty' ? 0 : 1;
  const completed = phase === 'complete' ? 1 : 0;
  return {
    started, succeeded: completed, failed: 0, inProgress: phase === 'running' ? 1 : 0,
    expired: 0, reported: completed, simulated: started,
    inputTokens: completed ? '12' : null, outputTokens: completed ? '34' : null,
  };
}

async function verifyModelStatus(ctx, phase) {
  const response = await ctx.hit(ctx.admin, 'get', modelStatus);
  assert.equal(response.status(), 200);
  ctx.assertNoStore(response);
  const value = await response.json();
  assert.deepEqual(Object.keys(value).sort(), [
    'approvedAccountCount', 'approvedLibraryCount', 'enabled', 'model',
    'monthlyCallLimit', 'timeoutSeconds', 'usage',
  ]);
  assert.equal(value.enabled, true);
  assert.equal(value.model, 'fixture-writer');
  assert.equal(value.approvedAccountCount, 1);
  assert.equal(value.approvedLibraryCount, 1);
  assert.equal(value.monthlyCallLimit, 100);
  assert.equal(value.timeoutSeconds, 15);
  const { month, ...usage } = value.usage;
  assert.match(month, /^\d{4}-(0[1-9]|1[0-2])$/);
  assert.deepEqual(usage, monthlyUsage(phase));
  if (phase === 'empty') {
    const denied = await ctx.hit(ctx.owner, 'get', modelStatus);
    assert.equal(denied.status(), 403);
    assert(!(await denied.text()).includes('fixture-writer'));
  }
  const publicMetadata = JSON.stringify(value);
  for (const secret of ['local-writing-protocol-fixture', '127.0.0.1', ctx.owner.username, ctx.noteTitle])
    assert(!publicMetadata.includes(secret), 'Model administration returned a private field');
  return value;
}

async function verifyAdminModelPage(ctx) {
  const complete = await verifyModelStatus(ctx, 'complete');
  const page = await ctx.openAs(ctx.admin, '/admin', 1440);
  const navigation = page.getByRole('navigation', { name: '主导航', exact: true });
  const config = ctx.button(navigation, '检索与模型配置');
  if (!await config.isVisible()) await page.locator('.nav-secondary > summary').click();
  await config.click();
  const writing = page.getByRole('region', { name: '写作模型', exact: true });
  await writing.getByText('fixture-writer', { exact: true }).waitFor();
  await writing.getByText('已启用', { exact: true }).waitFor();
  const usage = writing.getByRole('region', { name: '写作模型月度用量', exact: true });
  for (const label of ['已开始', '成功', '失败', '进行中', '输入令牌', '输出令牌'])
    await usage.getByText(label, { exact: true }).waitFor();
  await usage.getByText('12', { exact: true }).waitFor();
  await usage.getByText('34', { exact: true }).waitFor();
  const reload = page.waitForResponse(receipt =>
    new URL(receipt.url()).pathname === '/api' + modelStatus && receipt.request().method() === 'GET');
  reload.catch(() => {});
  await ctx.button(writing, '刷新写作模型状态').click();
  assert.equal((await reload).status(), 200);
  await page.route('**/api' + modelStatus, interception => interception.fulfill({
    status: 503, json: { message: 'synthetic status query interruption' },
  }), { times: 1 });
  await ctx.button(writing, '刷新写作模型状态').click();
  await writing.getByText('写作模型状态读取失败', { exact: true }).waitFor();
  assert.equal(await writing.getByText('fixture-writer', { exact: true }).count(), 0);
  await ctx.button(writing, '重新读取').click();
  await writing.getByText('fixture-writer', { exact: true }).waitFor();
  assert.equal(ctx.modelCalls.length, 1, 'Reading and refreshing status must not call the model');
  await ctx.screenshot(page, 'writing-model-administration', null);
  await page.context().close();
  ctx.record('仅平台管理员可读取写作模型启用状态、授权数量和月度计量；待处理与完成状态准确，刷新未启动模型且未返回凭据');
  return complete;
}

async function membership(ctx, libraryId, account, role) {
  return ctx.call(ctx.admin, 'put', '/libraries/' + libraryId + '/members', {
    userId: account.user.id, role, canDownload: true,
  });
}

async function noDerivative(ctx, actor, route, search, documentId, sensitive) {
  await expectHidden(ctx, actor, 'get', route, sensitive);
  await expectHidden(ctx, actor, 'post', route + '/download', sensitive);
  await expectHidden(ctx, actor, 'get', route + '/note-origin', sensitive);
  const result = await ctx.call(actor, 'get', search);
  assert(!result.items.some(item => item.id === documentId));
}

function lowercase(row) {
  return Object.fromEntries(Object.entries(row).map(([key, value]) => [key.toLowerCase(), value]));
}

async function verifyPublishedSubmission(ctx, page, saved, source) {
  const { admin, owner, call, hit, notePath, button, record } = ctx;
  const target = await call(admin, 'post', '/libraries', { name: '写作笔记沉淀验收库', description: '' });
  const peer = await ctx.account(admin, 'round147_target_reader');
  await membership(ctx, target.id, owner, 'EDITOR');
  await membership(ctx, target.id, peer, 'READER');
  const noteRoute = notePath(saved.id);
  const endpoint = noteRoute + '/submissions';
  const payload = { version: saved.version, libraryId: target.id };
  const choices = await call(owner, 'get', noteRoute + '/submission-targets?version=' + saved.version);
  assert(choices.some(item => item.id === target.id && item.canSubmit));
  const denied = await hit(peer, 'post', endpoint, payload);
  assert([403, 404].includes(denied.status()));
  const denial = await denied.text();
  assert(protectedDocumentPayload(saved, ctx).every(marker => !denial.includes(marker)));

  await button(page, '提交入库').click();
  const form = page.getByRole('dialog', { name: '提交入库', exact: true });
  await form.getByRole('combobox', { name: /目标共享库/ }).selectOption(String(target.id));
  const pending = page.waitForResponse(response =>
    new URL(response.url()).pathname === '/api' + endpoint && response.request().method() === 'POST');
  pending.catch(() => {});
  await button(form, '提交审核').click();
  const submitted = await pending;
  assert.equal(submitted.status(), 200);
  const receipt = await submitted.json();
  assert.equal(receipt.libraryId, target.id);
  assert.equal(receipt.noteVersion, saved.version);
  assert.equal(receipt.status, 'PENDING');
  await form.waitFor({ state: 'hidden' });
  const toggle = button(page, '入库记录');
  if (await toggle.getAttribute('aria-expanded') !== 'true') await toggle.click();
  const history = page.getByRole('region', { name: '入库记录', exact: true });
  await history.getByText('待审核', { exact: true }).waitFor();
  await ctx.screenshot(page, 'writing-source-review-pending', null);

  const duplicate = await call(owner, 'post', endpoint, payload);
  assert.equal(duplicate.documentId, receipt.documentId);
  const documents = await call(owner, 'get', endpoint);
  assert.deepEqual(documents.map(item => item.documentId), [receipt.documentId]);
  const bindings = await call(admin, 'get', '/admin/round147/submission-sources/' + receipt.documentId);
  assert.deepEqual(bindings.libraries, [source.libraryId]);
  assert.deepEqual(bindings.sources.map(lowercase), [{
    source_document_id: source.doc.id, source_library_id: source.libraryId,
    source_version: source.doc.version, dependency_kind: 'REQUIRED',
  }]);
  const route = '/documents/' + receipt.documentId;
  const sensitive = protectedDocumentPayload(saved, ctx);
  const search = '/search/fulltext?' + new URLSearchParams({
    libraryId: String(target.id), q: saved.title, mode: 'exact',
  });
  await noDerivative(ctx, peer, route, search, receipt.documentId, sensitive);

  const review = await call(admin, 'get', route);
  assert.equal(review.status, 'PENDING');
  assert.equal(review.parseState, 'READY');
  const provenance = await call(admin, 'get', route + '/note-origin');
  assert.equal(provenance.noteVersion, saved.version);
  assert.equal(provenance.sourceBound, true);
  assert.equal(provenance.writingBound, true);
  assert.deepEqual(provenance.evidence, []);
  const approval = { version: review.version, action: 'approve' };
  assert.equal((await hit(owner, 'post', route + '/transition', approval)).status(), 403);
  await call(admin, 'post', route + '/transition', approval);
  const approved = await call(owner, 'get', route);
  assert.equal(approved.status, 'PUBLISHED');
  assert(approved.content.includes(ctx.proposed), 'Reviewer must publish the intended document');
  await history.getByText('已发布', { exact: true }).waitFor();
  await noDerivative(ctx, peer, route, search, receipt.documentId, sensitive);
  record('写作来源笔记可从员工工作台入库，原资料版本只登记一次，需独立审核且仅有目标库权限的账号无法查看');

  await membership(ctx, source.libraryId, peer, 'READER');
  assert.equal((await call(peer, 'get', source.route)).version, source.doc.version);
  assert.equal((await call(peer, 'get', route)).content, approved.content);
  assert((await call(peer, 'get', search)).items.some(item => item.id === receipt.documentId));
  const accessible = await hit(peer, 'post', route + '/download');
  assert.equal(accessible.status(), 200);
  assert((await accessible.text()).includes(ctx.proposed));
  assert([200, 204].includes((await hit(admin, 'delete', source.memberRoute + '/' + peer.user.id)).status()));
  await noDerivative(ctx, peer, route, search, receipt.documentId, sensitive);
  assert.equal((await call(owner, 'get', route)).status, 'PUBLISHED');
  await membership(ctx, source.libraryId, peer, 'READER');
  assert.equal((await call(peer, 'get', route)).status, 'PUBLISHED');
  record('目标库读者获得来源权限后可检索、阅读和下载派生资料，撤权后相关路径立即隐藏，重新授权可恢复');
  return { receipt, targetId: target.id, peer, route, search, sensitive };
}

async function verifyPinnedSource(ctx, source, publication) {
  const { admin, owner, call, record } = ctx;
  const { peer, route, search, receipt, sensitive } = publication;
  await call(admin, 'put', source.route + '/access', {
    restricted: true, userIds: [admin.user.id, owner.user.id], version: source.doc.version,
  });
  assert((await call(owner, 'get', source.route)).version > source.doc.version);
  await expectHidden(ctx, peer, 'get', source.route, [source.doc.title]);
  await noDerivative(ctx, peer, route, search, receipt.documentId, sensitive);
  await noDerivative(ctx, owner, route, search, receipt.documentId, sensitive);
  record('来源资料的独立文档权限或版本变化后，派生资料继续遵守固定来源版本，包含已获原始库访问权的账号');
}

module.exports = { verifyModelStatus, verifyAdminModelPage, verifyPublishedSubmission, verifyPinnedSource };
