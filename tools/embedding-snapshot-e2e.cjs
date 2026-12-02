// Invoked after TC-024-01 on the same isolated app and local TLS model fixture.
module.exports = async function snapshotFlow({ owner, editor, page, drawer, id, library, oldBuild }) {
  const { fs, path, root, assert, get, change, until } = require('./governance-e2e-support.cjs');
  const crypto = require('crypto');
  const base = `/api/admin/embedding-index/documents/${id}`, checks = [], errors = [];
  page.on('pageerror', e => errors.push(e.message));
  const state = () => get(owner, base);
  const revision = async () => { const s = await state(); return { documentVersion: s.documentVersion, buildId: s.buildId }; };
  const model = () => get(owner, '/api/admin/_embedding-fixture/state');
  const raw = () => get(owner, `/api/admin/_embedding-fixture/snapshot/${id}`);
  const sources = await raw();
  const beforeCalls = await model();
  const disclosure = drawer.getByRole('button', { name: '索引快照与恢复', exact: true });
  assert.equal(await disclosure.getAttribute('aria-expanded'), 'false');
  await drawer.getByRole('button', { name: '索引发布记录', exact: true }).click();
  await disclosure.click();
  await drawer.getByText('尚未保存索引快照', { exact: true }).waitFor();
  await drawer.getByRole('button', { name: '保存当前索引快照', exact: true }).click();
  await drawer.getByRole('button', { name: '恢复前检查', exact: true }).waitFor();
  const records = await get(owner, base + '/snapshots');
  assert.equal(records.length, 1); const saved = records[0];
  assert.equal(saved.indexedChunks, 44); assert.equal(saved.sourceBuildId, oldBuild);
  assert.equal(JSON.stringify(saved).includes('embedding'), false);
  checks.push('默认收起、空状态、网页保存44段独立快照与字段最小化');
  await drawer.getByRole('button', { name: '恢复前检查', exact: true }).click();
  await drawer.getByText('检查通过，请确认恢复', { exact: true }).waitFor();
  assert.equal((await state()).buildId, oldBuild);
  await page.getByText('当前索引快照已保存，同一代际不会重复保存', { exact: true }).waitFor({ state: 'hidden' });
  await drawer.getByRole('button', { name: '确认恢复索引', exact: true }).scrollIntoViewIfNeeded();
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-snapshot-desktop.png'), animations: 'disabled' });
  await page.setViewportSize({ width: 390, height: 844 });
  await drawer.getByRole('button', { name: '确认恢复索引', exact: true }).scrollIntoViewIfNeeded();
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth + 1), false);
  assert.equal(await drawer.locator('.ant-drawer-body').evaluate(e => e.scrollWidth > e.clientWidth + 1), false);
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-snapshot-mobile.png'), animations: 'disabled' });
  checks.push('恢复前检查无写入，桌面和390px手机确认布局无横向溢出');
  const route = `**/api/admin/embedding-index/documents/${id}/snapshots`;
  await page.route(route, r => r.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"fixture unavailable"}' }));
  await drawer.getByText('无法读取快照，已隐藏旧记录及恢复操作', { exact: true }).waitFor();
  assert.equal(await drawer.getByRole('button', { name: '确认恢复索引', exact: true }).count(), 0);
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-snapshot-error.png'), animations: 'disabled' });
  await page.unroute(route); await drawer.getByRole('button', { name: /^重\s*试$/ }).click();
  await drawer.getByRole('button', { name: '恢复前检查', exact: true }).waitFor();
  checks.push('503隐藏旧快照和恢复操作，重试恢复列表');
  assert.equal((await editor.context.get(base + '/snapshots')).status(), 403);
  const p = await (await change(owner, 'post', `${base}/snapshots/${saved.id}/preview`, await revision())).json();
  const invalid = await owner.context.post(`${base}/snapshots/${saved.id}/restore`, { headers: owner.headers, data: { documentVersion: p.documentVersion, buildId: p.buildId, token: '0'.repeat(64) } });
  assert.equal(invalid.status(), 409); assert.equal((await state()).buildId, oldBuild);
  checks.push('普通编辑403与错误恢复令牌409，当前索引未被覆盖');
  await change(owner, 'delete', base, await revision());
  await until(async () => (await state()).buildId === null, 'index removed');
  await drawer.getByText('未建立索引', { exact: true }).waitFor();
  await drawer.getByRole('button', { name: '恢复前检查', exact: true }).click();
  await drawer.getByText('检查通过，请确认恢复', { exact: true }).waitFor();
  await drawer.getByRole('button', { name: '确认恢复索引', exact: true }).click();
  await until(async () => { const s = await state(); return s.buildId != null && s.buildId !== oldBuild; }, 'snapshot restored');
  const restored = await state(), rows = await raw();
  assert.deepEqual(rows.rows.map(({ buildId, ...v }) => v), sources.rows.map(({ buildId, ...v }) => v));
  assert.equal(restored.state, 'READY');
  const afterCalls = await model();
  assert.equal(afterCalls.indexCalls, beforeCalls.indexCalls); assert.equal(afterCalls.queryCalls, beforeCalls.queryCalls);
  checks.push('当前向量移除后由独立快照恢复，44段定位和哈希一致，恢复不调用模型');
  await drawer.getByRole('button', { name: '删除快照', exact: true }).click();
  await page.getByRole('dialog', { name: '永久删除此快照？', exact: true }).getByRole('button', { name: '删除快照', exact: true }).click();
  await drawer.getByText('尚未保存索引快照', { exact: true }).waitFor();
  assert.equal((await state()).buildId, restored.buildId);
  assert.deepEqual(errors, []);
  checks.push('确认手动删除快照后当前索引保留，无浏览器异常');
  const hash = file => crypto.createHash('sha256').update(fs.readFileSync(path.join(root, file))).digest('hex');
  fs.writeFileSync(path.join(root, 'docs/evidence/embedding-snapshot-e2e-summary.json'), JSON.stringify({
    recordedAt: new Date().toISOString(), schema: 'zhixu_security_test', schemaVersion: '72',
    passed: checks.length, failed: 0, checks, browserErrors: 0, realModelCalls: false,
    modelQualityEvaluated: false, formalAcceptance: false, indexedChunks: 44,
    backendSha256: hash('backend/src/main/java/cn/zhixu/knowledge/search/EmbeddingSnapshotService.java'),
    frontendSha256: hash('frontend/src/components/EmbeddingSnapshots.tsx'),
  }, null, 2));
  console.log(`Snapshot UI: ${checks.length} checks passed.`);
};
