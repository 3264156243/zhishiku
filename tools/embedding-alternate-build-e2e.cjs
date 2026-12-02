const { fs, path, root, assert, get, change, until } = require('./governance-e2e-support.cjs');
const { createHash } = require('node:crypto');

module.exports = async function alternateBuild({ owner, editor, page, drawer, id, library, ask }) {
  const checks = [];
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  const base = '/api/admin/embedding-index';
  const migration = `${base}/libraries/${library}/migration-target`;
  const jobs = `${base}/documents/${id}/target-jobs`;
  const fixture = '/api/admin/_embedding-fixture';
  const index = () => get(owner, `${fixture}/snapshot/${id}`);
  const model = () => get(owner, `${fixture}/state`);
  const primary = await index();
  const firstModel = await model();
  const details = await get(owner, `${base}/documents/${id}`);
  assert.equal((await get(owner, migration)).target.version, 0);
  await change(owner, 'put', migration, { version: 0, model: 'example/embedding-next', dimensions: 1536 });
  const data = { documentVersion: details.documentVersion, targetVersion: 1 };
  assert.equal((await owner.context.post(jobs, { headers: owner.headers, data })).status(), 409);
  assert.equal((await editor.context.post(jobs, { headers: editor.headers, data })).status(), 403);
  assert.equal((await model()).alternateCalls, firstModel.alternateCalls);
  await drawer.getByRole('button', { name: '模型迁移准备', exact: true }).click();
  await drawer.getByRole('button', { name: '核验模型接口', exact: true }).click();
  await drawer.getByText('模型接口核验通过', { exact: true }).waitFor();
  assert.equal((await get(owner, migration)).targetBuildAvailable, true);
  assert.equal((await model()).probeCalls, firstModel.probeCalls + 1);
  checks.push('批准范围内仍需当前版本的接口核验，未经核验或普通编辑提交均被拒绝');

  await change(owner, 'post', fixture + '/control', { mode: 'alternate-fail-second' });
  await drawer.getByRole('button', { name: '目标索引构建', exact: true }).click();
  await drawer.getByText('可构建独立候选，当前模型继续提供检索', { exact: true }).waitFor();
  await drawer.getByRole('button', { name: '构建目标索引', exact: true }).click();
  const confirmation = page.getByRole('dialog', { name: '构建目标索引？', exact: true });
  await confirmation.getByText(/资料正文片段将发送至已批准的 example\/embedding-next/).waitFor();
  await confirmation.getByRole('button', { name: '确认构建', exact: true }).click();
  await drawer.getByText('等待重试', { exact: true }).waitFor();
  const waiting = (await get(owner, jobs))[0];
  assert.equal(waiting.completedChunks, 21);
  assert.deepEqual(await index(), primary);
  await ask();
  checks.push('真实后台运行 1536 维构建，第二批失败保留 21 段，等待重试时原模型仍可检索引用');

  await until(async () => (await get(owner, jobs))[0].state === 'SUCCEEDED', 'alternate retry completes');
  await drawer.getByText('候选已就绪', { exact: true }).waitFor();
  const built = (await get(owner, jobs))[0];
  assert.equal(built.totalChunks, 44);
  assert.equal(built.completedChunks, 44);
  assert.deepEqual(built.profile, { provider: 'siliconflow', model: 'example/embedding-next', dimensions: 1536 });
  assert.equal(built.appliedBuildId, null);
  assert.equal((await owner.context.post(jobs + '/' + built.generationId + '/switch-preview', { headers: owner.headers, data: {} })).status(), 409);
  assert.equal(await drawer.getByRole('button', { name: '切换前核对', exact: true }).count(), 0);
  assert.equal((await owner.context.post(`${base}/libraries/${library}/candidate-switch/build`,
    { headers: owner.headers, data: { targetVersion: 1, token: '0'.repeat(64) } })).status(), 409);
  assert.deepEqual(await index(), primary);
  const actual = await model();
  assert.deepEqual(actual.alternateBatchSizes, [21, 21, 21, 2]);
  assert.equal(actual.indexCalls, firstModel.indexCalls);
  assert.equal(actual.queryCalls, firstModel.queryCalls + 1);
  checks.push('候选通过自动重试完成 44 段，运行索引保持一致，跨模型单份切换及整库批量构建仍被拒绝');

  await drawer.getByRole('button', { name: '模型迁移准备', exact: true }).click();
  await page.setViewportSize({ width: 390, height: 844 });
  await drawer.getByText('候选已就绪', { exact: true }).evaluate(element => element.scrollIntoView({ block: 'center' }));
  assert.equal(await drawer.locator('.ant-drawer-body').evaluate(e => e.scrollWidth > e.clientWidth + 1), false);
  assert.deepEqual(errors, []);
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-alternate-build-mobile.png'), animations: 'disabled' });
  checks.push('390px 管理端显示候选模型、维度和进度，无横向溢出及浏览器异常');

  const fingerprint = file => createHash('sha256').update(fs.readFileSync(path.join(root, file))).digest('hex');
  fs.writeFileSync(path.join(root, 'docs/evidence/embedding-alternate-build-e2e-summary.json'), JSON.stringify({
    recordedAt: new Date().toISOString(), schema: 'zhixu_security_test', schemaVersion: '77',
    passed: checks.length, failed: 0, checks, candidateDimensions: 1536, candidateChunks: built.totalChunks,
    activeGenerationUnchanged: true, realModelCalls: false, browserErrors: errors.length,
    backendSha256: fingerprint('backend/src/main/java/cn/zhixu/knowledge/search/EmbeddingTargetJobs.java'),
    frontendSha256: fingerprint('frontend/src/components/EmbeddingTargetBuild.tsx'),
  }, null, 2));
  console.log(`Alternate target build UI: ${checks.length} checks passed.`);
};
