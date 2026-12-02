// Read-only migration preparation on the same isolated TLS fixture, after original TC-024-01.
module.exports = async function migrationFlow({ owner, editor, page, drawer, id, library }) {
  const { fs, path, root, assert, get, change, until } = require('./governance-e2e-support.cjs');
  const crypto = require('crypto');
  const prefix = `/api/admin/embedding-index/libraries/${library}/migration-target`, checks = [], errors = [];
  page.on('pageerror', error => errors.push(error.message));
  const model = () => get(owner, '/api/admin/_embedding-fixture/state');
  const index = () => get(owner, `/api/admin/embedding-index/documents/${id}`);
  const original = await index(), calls = await model();
  await page.bringToFront();
  await page.setViewportSize({ width: 1440, height: 1000 });
  const snapshots = drawer.getByRole('button', { name: '索引快照与恢复', exact: true });
  if (await snapshots.getAttribute('aria-expanded') === 'true') await snapshots.click();
  const disclosure = drawer.getByRole('button', { name: '模型迁移准备', exact: true });
  assert.equal(await disclosure.getAttribute('aria-expanded'), 'false'); await disclosure.click();
  await drawer.getByText('尚未保存迁移目标。上方默认值来自当前运行配置。', { exact: true }).waitFor();
  assert.equal(await drawer.getByRole('button', { name: '核对迁移影响', exact: true }).isDisabled(), true);
  await drawer.getByRole('button', { name: '保存迁移目标', exact: true }).click();
  await drawer.getByText('已保存目标 V1。', { exact: true }).waitFor();
  await until(async () => await drawer.getByRole('button', { name: '核对迁移影响', exact: true }).isEnabled(), 'preview enabled');
  await drawer.getByRole('button', { name: '核对迁移影响', exact: true }).click();
  const report = drawer.getByRole('region', { name: '迁移影响清单', exact: true });
  await report.getByText('兼容检查通过，尚未执行迁移', { exact: true }).waitFor();
  await report.getByText('可保留', { exact: true }).waitFor();
  const first = await (await change(owner, 'post', prefix + '/preview', { version: 1 })).json();
  assert.equal(first.keep, 1); assert.equal(first.targetChunks, 44); assert.equal(first.estimatedVectorBytes, 44 * 4096);
  assert.equal((await index()).buildId, original.buildId);
  checks.push('默认收起，未保存目标不可核对，保存V1后44段原索引元数据可保留且不切换');
  await drawer.getByLabel('目标模型标识', { exact: true }).fill('example/embedding-next');
  await drawer.getByLabel('目标向量维度', { exact: true }).fill('1536');
  assert.equal(await report.count(), 0); assert.equal(await drawer.getByRole('button', { name: '核对迁移影响', exact: true }).isDisabled(), true);
  await drawer.getByRole('button', { name: '保存迁移目标', exact: true }).click();
  await drawer.getByText('已保存目标 V2。', { exact: true }).waitFor();
  await until(async () => await drawer.getByRole('button', { name: '核对迁移影响', exact: true }).isEnabled(), 'saved target ready');
  await drawer.getByRole('button', { name: '核对迁移影响', exact: true }).click();
  await report.getByText('迁移前仍有事项需要处理', { exact: true }).waitFor();
  await report.getByText('目标维度超出当前1024维索引存储上限，需要先升级向量存储结构', { exact: true }).waitFor();
  await report.getByText('需重建', { exact: true }).waitFor();
  await drawer.locator('summary').filter({ hasText: '目标配置历史' }).click();
  await drawer.getByText('V1 · BAAI/bge-m3 · 1024 维', { exact: true }).waitFor();
  await drawer.getByText('V2 · example/embedding-next · 1536 维', { exact: true }).waitFor();
  await report.scrollIntoViewIfNeeded();
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-migration-desktop.png'), animations: 'disabled' });
  await page.setViewportSize({ width: 390, height: 844 }); await report.scrollIntoViewIfNeeded();
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth + 1), false);
  assert.equal(await drawer.locator('.ant-drawer-body').evaluate(e => e.scrollWidth > e.clientWidth + 1), false);
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-migration-mobile.png'), animations: 'disabled' });
  checks.push('未保存修改隐藏旧报告，异构1536维目标明确阻断，V1/V2历史、桌面和手机可读');
  const route = `**/api/admin/embedding-index/libraries/${library}/migration-target/preview`;
  await page.route(route, r => r.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"fixture unavailable"}' }));
  await drawer.getByText('无法核对迁移影响，已隐藏旧清单', { exact: true }).waitFor();
  assert.equal(await report.count(), 0);
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-migration-error.png'), animations: 'disabled' });
  await page.unroute(route);
  await drawer.getByRole('button', { name: '重新载入', exact: true }).last().click();
  console.log('After migration reload buttons:', await drawer.getByRole('button').allTextContents());
  await until(async () => await drawer.getByRole('button', { name: '核对迁移影响', exact: true }).isEnabled(), 'configuration reloaded');
  await drawer.getByRole('button', { name: '核对迁移影响', exact: true }).click();
  await report.getByText('迁移前仍有事项需要处理', { exact: true }).waitFor();
  assert.equal((await editor.context.get(prefix)).status(), 403);
  const stale = await owner.context.put(prefix, { headers: owner.headers, data: { version: 1, model: 'example/stale', dimensions: 768 } });
  assert.equal(stale.status(), 409); assert.equal((await get(owner, prefix)).target.version, 2);
  const after = await model(); assert.equal(after.indexCalls, calls.indexCalls); assert.equal(after.queryCalls, calls.queryCalls);
  assert.equal(after.probeCalls, calls.probeCalls);
  assert.equal((await index()).buildId, original.buildId);
  checks.push('503隐藏和重新载入恢复，普通编辑403及旧版本409，保存和预检均未调用模型或改动索引');
  const checkModel = drawer.getByRole('button', { name: '核验模型接口', exact: true });
  assert.equal((await owner.context.post(prefix + '/probe', { data: { version: 2 } })).status(), 403);
  assert.equal((await editor.context.post(prefix + '/probe', { headers: editor.headers, data: { version: 2 } })).status(), 403);
  assert.equal((await owner.context.post(prefix + '/probe', { headers: owner.headers, data: { version: 1 } })).status(), 409);
  assert.equal((await model()).probeCalls, calls.probeCalls);
  await checkModel.click();
  await drawer.getByText('模型接口核验通过', { exact: true }).waitFor();
  await drawer.getByText(/已确认目标 V2 返回 1536 维向量/).waitFor();
  await drawer.getByText('模型接口核验通过', { exact: true }).evaluate(element => element.scrollIntoView({ block: 'center' }));
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-migration-probe-mobile.png'), animations: 'disabled' });
  assert.equal(await drawer.locator('.ant-drawer-body').evaluate(e => e.scrollWidth > e.clientWidth + 1), false);
  await change(owner, 'post', '/api/admin/_embedding-fixture/control', { mode: 'probe-wrong-dimension' });
  await checkModel.click();
  await drawer.getByText('模型接口核验未通过', { exact: true }).waitFor();
  const checked = await model();
  assert.equal(checked.probeCalls, calls.probeCalls + 2);
  assert.equal(checked.indexCalls, calls.indexCalls);
  assert.equal(checked.queryCalls, calls.queryCalls);
  assert.equal((await index()).buildId, original.buildId);
  await report.getByText('目标仅获准核验接口，候选构建和查询尚未接入', { exact: true }).waitFor();
  checks.push('仅发送固定样例，1536维契约通过，错误维度被拒，普通编辑、缺CSRF及旧目标均无模型调用，当前索引保留');
  console.log('Migration preparation: configuration, history, error recovery and no model calls checked.');
  const document = await get(owner, `/api/documents/${id}`);
  const editorId = (await get(owner, '/api/admin/users')).find(u => u.username !== 'admin' && u.username.startsWith('qa_index_acceptance_1_')).id;
  await change(owner, 'put', `/api/documents/${id}/access`, { restricted: true, userIds: [editorId], version: document.version });
  assert.equal((await owner.context.post(prefix + '/preview', { headers: owner.headers, data: { version: 2 } })).status(), 404);
  try {
    await drawer.getByText('无法核对迁移影响，已隐藏旧清单', { exact: true }).waitFor();
  } catch (error) {
    await page.screenshot({ path: path.join(root, '.local/embedding-migration-revocation-failure.png'), animations: 'disabled' });
    console.log('Migration revocation state:', await drawer.innerText());
    throw error;
  }
  assert.equal(await report.count(), 0);
  assert.deepEqual(errors, []);
  checks.push('任一资料撤权后整份旧报告隐藏，不返回局部标题或统计，无浏览器异常');
  const hash = f => crypto.createHash('sha256').update(fs.readFileSync(path.join(root, f))).digest('hex');
  fs.writeFileSync(path.join(root, 'docs/evidence/embedding-migration-e2e-summary.json'), JSON.stringify({
    recordedAt: new Date().toISOString(), schema: 'zhixu_security_test', schemaVersion: '76',
    passed: checks.length, failed: 0, checks, browserErrors: 0, realModelCalls: false, formalAcceptance: false,
    runtimeModelUnchanged: true, targetVersionsChecked: [1, 2], actualMigrationExecuted: false,
    backendSha256: hash('backend/src/main/java/cn/zhixu/knowledge/search/EmbeddingMigrationService.java'),
    frontendSha256: hash('frontend/src/components/EmbeddingMigration.tsx'),
  }, null, 2));
  console.log(`Migration preparation UI: ${checks.length} checks passed.`);
};
