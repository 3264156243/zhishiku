// Worker disabled. Long-document API checks and persisted synthetic progress rendering are separate from JUnit worker tests.
const { fs, path, root, assert, get, change, until, setup, openUi, passed, report, run } = require('./governance-e2e-support.cjs');
const { execFileSync } = require('child_process');
const crypto = require('crypto');
async function main() {
  const { owner, editor, editorId, library } = await setup('embedding_batch');
  assert.equal(library, Number(fs.readFileSync(path.join(root, '.local/e2e-index-library-id'), 'utf8')));
  const base = '/api/admin/embedding-index';
  const body = '差旅制度' + '企😀业'.repeat(4200);
  const uploaded = await editor.context.post(`/api/libraries/${library}/documents`, { headers: editor.headers,
    multipart: { file: { name: '长文分批展示.txt', mimeType: 'text/plain', buffer: Buffer.from(body) } } });
  assert.equal(uploaded.status(), 200);
  const target = (await uploaded.json()).id;
  await change(editor, 'post', `/api/documents/${target}/transition`, { version: 0, action: 'submit' });
  await change(owner, 'post', `/api/documents/${target}/transition`, { version: 1, action: 'approve' });
  const page = await openUi(); const errors = []; page.on('pageerror', e => errors.push(e.message));
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '处理任务', exact: true }).click();
  await page.getByRole('button', { name: '索引任务', exact: true }).click();
  const drawer = page.getByRole('dialog', { name: '向量检索试用', exact: true });
  const choice = page.getByRole('combobox', { name: '选择测试资料', exact: true });
  await page.locator('.ant-select').filter({ has: choice }).click();
  await page.locator('.ant-select-dropdown:visible').getByText('长文分批展示', { exact: true }).click();
  await drawer.getByRole('button', { name: '建立索引', exact: true }).click();
  await page.getByRole('dialog', { name: '建立索引？', exact: true }).getByRole('button', { name: '建立索引', exact: true }).click();
  await until(async () => (await get(owner, `${base}/libraries/${library}/jobs`))[0]?.state === 'QUEUED', 'long document accepted');
  const job = (await get(owner, `${base}/libraries/${library}/jobs`))[0];
  assert.equal(job.documentId, target);
  passed('处理任务页可打开索引面板，真实网页提交超过32段长文，后台持久排队');
  execFileSync('py', ['-3.13', path.join(root, 'tools/embedding-batch-ui-fixture.py'), '--document', String(target), '--run', job.runId], { cwd: root, stdio: 'pipe' });
  const total = Math.ceil([...body].length / 240);
  await drawer.getByText(`已暂存 32/${total} 段`, { exact: true }).waitFor();
  await drawer.getByText('等待自动重试', { exact: true }).waitFor();
  await drawer.getByText(/已完成批次暂存，原索引保留/).waitFor();
  assert.equal((await get(owner, `${base}/documents/${target}`)).state, 'MISSING');
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-batch-desktop.png'), fullPage: false, animations: 'disabled' });
  passed('独立持久合成检查点驱动网页显示32/53暂存进度、退避和原索引保留；不冒充模型执行');
  await page.setViewportSize({ width: 390, height: 844 });
  await until(async () => { const box = await drawer.boundingBox(); return box && box.x >= -.5 && box.x + box.width <= 390.5; }, 'mobile geometry');
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth + 1), false);
  await drawer.getByText(`已暂存 32/${total} 段`, { exact: true }).waitFor();
  await page.screenshot({ path: path.join(root, 'docs/evidence/embedding-batch-mobile.png'), fullPage: false, animations: 'disabled' });
  passed('手机390px进度、状态和取消动作无横向溢出');
  await drawer.getByRole('button', { name: '取消任务', exact: true }).click();
  await page.getByRole('dialog', { name: '取消此索引任务？', exact: true }).getByRole('button', { name: '取消任务', exact: true }).click();
  await drawer.getByText('已取消', { exact: true }).waitFor();
  await drawer.getByText(`已暂存 0/${total} 段`, { exact: true }).waitFor();
  const stale = await owner.context.post(`${base}/documents/${target}/jobs/retry`, { headers: owner.headers, data: { version: job.version } });
  assert.equal(stale.status(), 409);
  await drawer.getByRole('button', { name: /^重\s*试$/ }).click();
  await page.getByRole('dialog', { name: '重新建立此资料的索引？', exact: true }).getByRole('button', { name: /^重\s*试$/ }).click();
  await until(async () => { const current = (await get(owner, `${base}/libraries/${library}/jobs`))[0]; return current.runId !== job.runId && current.completedChunks === 0 && current.state === 'QUEUED'; }, 'manual fresh generation');
  passed('真实取消接口清空暂存进度，旧版本409，手动重试创建新代际');
  const current = await get(owner, `/api/documents/${target}`);
  await change(owner, 'put', `/api/documents/${target}/access`, { version: current.version, restricted: true, userIds: [editorId] });
  await until(async () => await drawer.getByText('长文分批展示', { exact: true }).count() === 0, 'lost access hides title');
  assert.equal((await editor.context.get(`${base}/libraries/${library}/jobs`)).status(), 403);
  assert.equal(errors.length, 0);
  passed('撤权后任务标题和进度隐藏，普通编辑不能访问后台，浏览器无异常');
  const hash = relative => crypto.createHash('sha256').update(fs.readFileSync(path.join(root, relative))).digest('hex');
  report('embedding-batch', { backendJarSha256: hash('backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
    frontendComponentSha256: hash('frontend/src/components/EmbeddingIndex.tsx'), taskPageSha256: hash('frontend/src/pages/Tasks.tsx'),
    browserErrors: errors.length, realModelCalls: false, runnerDisabled: true, syntheticCheckpointForRenderingOnly: true, formalAcceptance: false });
}
run(main, 'embedding-batch');
