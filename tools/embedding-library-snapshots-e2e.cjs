const crypto = require('node:crypto');
const { fs, path, root, assert, get, change, upload } = require('./governance-e2e-support.cjs');

module.exports = async function librarySnapshots({ owner, editor, page, drawer, id, library }) {
  const checks = [];
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  const base = '/api/admin/embedding-index';
  const snapshots = `${base}/libraries/${library}/snapshots`;
  const fixture = '/api/admin/_embedding-fixture';
  const second = await upload(editor, owner, library, '整库快照第二份资料');
  await change(owner, 'post', `${base}/documents/${second}`);
  const current = () => Promise.all(
    [id, second].map(async document => (await get(owner, `${base}/documents/${document}`)).buildId)
  );
  const prior = await current();
  const modelCalls = () => get(owner, fixture + '/state');
  const beforeSave = await modelCalls();

  await drawer.locator('.ant-drawer-close').click();
  await page.getByRole('button', { name: '索引任务', exact: true }).click();
  const disclosure = drawer.getByRole('button', { name: '整库快照与恢复', exact: true });
  assert.equal(await disclosure.getAttribute('aria-expanded'), 'false');
  await disclosure.click();
  await drawer.getByText('尚未保存整库快照', { exact: true }).waitFor();
  await drawer.getByRole('button', { name: '保存整库快照', exact: true }).click();
  const savedMessage = page.getByText('已保存 2 份资料的索引快照', { exact: true });
  await savedMessage.waitFor();
  const entry = (await get(owner, snapshots))[0];
  assert.equal(entry.complete, true);
  assert.equal(entry.snapshot.documents, 2);
  assert.equal(entry.snapshot.chunks, 45);
  assert.equal((await modelCalls()).indexCalls, beforeSave.indexCalls);
  assert.deepEqual(await current(), prior);
  checks.push('管理端默认收起，不选资料可保存两份索引，无模型调用');

  for (const document of [id, second]) await change(owner, 'post', `${base}/documents/${document}`);
  const rebuilt = await current();
  assert.notEqual(rebuilt[0], prior[0]);
  assert.notEqual(rebuilt[1], prior[1]);
  const check = drawer.getByRole('button', { name: '核对恢复条件', exact: true });
  await check.click();
  const confirm = drawer.getByRole('button', { name: '确认恢复整库索引', exact: true });
  await confirm.waitFor();
  const endpoint = `${snapshots}/${entry.snapshot.id}`;
  const { token } = await (await change(owner, 'post', endpoint + '/preview')).json();
  assert.equal((await owner.context.post(endpoint + '/restore', {
    headers: owner.headers, data: { token: '0'.repeat(64) },
  })).status(), 409);
  assert.equal((await owner.context.post(endpoint + '/restore', { data: { token } })).status(), 403);
  assert.equal((await editor.context.get(snapshots)).status(), 403);
  assert.deepEqual(await current(), rebuilt);
  await savedMessage.waitFor({ state: 'hidden' });
  await confirm.evaluate(element => element.scrollIntoView({ block: 'center' }));
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-library-snapshots-desktop.png'), animations: 'disabled' });
  await page.setViewportSize({ width: 390, height: 844 });
  await confirm.evaluate(element => element.scrollIntoView({ block: 'center' }));
  assert.equal(await drawer.locator('.ant-drawer-body').evaluate(element => element.scrollWidth > element.clientWidth + 1), false);
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth + 1), false);
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-library-snapshots-mobile.png'), animations: 'disabled' });
  checks.push('核对只读且支持窄屏，拒绝错误令牌、缺少 CSRF 及普通编辑访问');

  const beforeRestore = await modelCalls();
  await confirm.click();
  await page.getByText('已恢复 2 份资料的索引', { exact: true }).waitFor();
  const restored = await current();
  assert.notEqual(restored[0], rebuilt[0]);
  assert.notEqual(restored[1], rebuilt[1]);
  assert.deepEqual(await modelCalls(), beforeRestore);
  assert.equal((await owner.context.post(endpoint + '/restore', {
    headers: owner.headers, data: { token },
  })).status(), 409);
  checks.push('一次确认恢复两份资料并发布新索引，无模型调用，已用令牌失效');

  await check.click();
  await confirm.waitFor();
  const access = await get(owner, `/api/documents/${second}/access`);
  const editorAccount = (await get(owner, '/api/admin/users')).find(user => user.username.startsWith('qa_index_acceptance_1_'));
  await change(owner, 'put', `/api/documents/${second}/access`, {
    version: access.version, restricted: true, userIds: [editorAccount.id],
  });
  await drawer.getByText('无法读取整库快照', { exact: true }).waitFor();
  assert.equal(await confirm.count(), 0);
  assert.equal(await check.count(), 0);
  assert.deepEqual(errors, []);
  checks.push('真实资料撤权后自动隐藏历史和恢复入口，无浏览器异常');

  const digest = file => crypto.createHash('sha256').update(fs.readFileSync(path.join(root, file))).digest('hex');
  fs.writeFileSync(path.join(root, 'docs/evidence/embedding-library-snapshots-e2e-summary.json'), JSON.stringify({
    recordedAt: new Date().toISOString(), schema: 'zhixu_security_test', schemaVersion: '75',
    documentsRestored: 2, chunks: 45, realModelCalls: false, formalAcceptance: false,
    passed: checks.length, failed: 0, browserErrors: errors.length, checks,
    backendSha256: digest('backend/src/main/java/cn/zhixu/knowledge/search/EmbeddingLibrarySnapshots.java'),
    frontendSha256: digest('frontend/src/components/EmbeddingLibrarySnapshots.tsx'),
  }, null, 2));
  console.log(`Library snapshots UI: ${checks.length} checks passed.`);
};
