// Each original case runs against an independently reset MySQL schema and a real HTTP app.
const { fs, path, root, assert, password, get, change, until, setup, openUi, passed, report, run } = require('./governance-e2e-support.cjs');
const crypto = require('crypto');
const number = Number(process.env.INDEX_ACCEPTANCE_CASE);
assert.ok([1, 2, 3].includes(number));
const evidencePrefix = process.env.INDEX_ACCEPTANCE_ARTIFACT_PREFIX || 'index-acceptance';
assert.match(evidencePrefix, /^[a-z0-9][a-z0-9-]{0,39}$/);
const question = '出差报销需要哪种票据？';
const policy = '虚构验收制度：差旅住宿报销凭证须为电子住宿发票，申请需在返回后七日内提交。';
const body = '制度背景' + '企😀业'.repeat(1700) + policy + '资料说明' + '企😀业'.repeat(1700);
async function main() {
  const { owner, editor, editorName, library } = await setup('index_acceptance_' + number);
  assert.equal(library, Number(fs.readFileSync(path.join(root, '.local/e2e-index-library-id'), 'utf8')));
  const base = '/api/admin/embedding-index', fixture = '/api/admin/_embedding-fixture';
  const upload = await editor.context.post(`/api/libraries/${library}/documents`, { headers: editor.headers,
    multipart: { file: { name: '长文索引验收.txt', mimeType: 'text/plain', buffer: Buffer.from(body) } } });
  assert.equal(upload.status(), 200); const id = (await upload.json()).id;
  await change(editor, 'post', `/api/documents/${id}/transition`, { version: 0, action: 'submit' });
  await change(owner, 'post', `/api/documents/${id}/transition`, { version: 1, action: 'approve' });
  const page = await openUi(); const errors = []; page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '处理任务', exact: true }).click();
  await page.getByRole('button', { name: '索引任务', exact: true }).click();
  const drawer = page.getByRole('dialog', { name: '向量检索试用', exact: true });
  const selector = page.getByRole('combobox', { name: '选择测试资料', exact: true });
  await page.locator('.ant-select').filter({ has: selector }).click();
  await page.locator('.ant-select-dropdown:visible').getByText('长文索引验收', { exact: true }).click();
  async function submit(label) {
    await drawer.getByRole('button', { name: label, exact: true }).click();
    const response = page.waitForResponse(r => r.url().endsWith(`${base}/documents/${id}/jobs`) && r.request().method() === 'POST');
    await page.getByRole('dialog', { name: label + '？', exact: true }).getByRole('button', { name: label, exact: true }).click();
    assert.equal((await response).status(), 202);
  }
  const job = async () => (await get(owner, `${base}/libraries/${library}/jobs`)).find(j => j.documentId === id);
  const snapshot = () => get(owner, `${fixture}/snapshot/${id}`);
  const control = mode => change(owner, 'post', fixture + '/control', { mode });
  function whole(value, expectedBuild) {
    assert.equal(value.model, 'BAAI/bge-m3'); assert.equal(value.dimensions, 1024);
    assert.ok(value.rows.length > 32 && value.rows.length <= 512);
    assert.equal(new Set(value.rows.map(r => r.buildId)).size, 1);
    if (expectedBuild) assert.equal(value.rows[0].buildId, expectedBuild);
    let offset = 0;
    for (let i = 0; i < value.rows.length; i++) {
      const row = value.rows[i]; assert.equal(row.number, i); assert.equal(row.revision, 1);
      assert.equal(row.segment, -1); assert.equal(row.start, offset); assert.equal(row.bytes, 4096);
      assert.ok(row.end > row.start && row.end <= body.length);
      assert.ok([...body.slice(row.start, row.end)].length <= 240);
      assert.ok(!(body.charCodeAt(row.start) >= 0xdc00 && body.charCodeAt(row.start) <= 0xdfff));
      offset = row.end;
    }
    assert.equal(offset, body.length); return value.rows[0].buildId;
  }
  async function ask() {
    const session = await (await change(editor, 'post', '/api/conversations/scoped', { libraryIds: [library], title: '长文检索验收' })).json();
    const detail = await (await change(editor, 'post', `/api/conversations/${session.id}/turns`, {
      version: session.version, requestId: crypto.randomUUID(), question,
    })).json();
    const turn = detail.turns.at(-1); assert.equal(turn.strategy, 'authorized-hybrid-v1');
    const index = turn.evidence.findIndex(e => e.documentId === id && e.snippet.includes('电子住宿发票'));
    assert.ok(index >= 0, 'Relevant long-document block is retrievable');
    const cited = await get(editor, `/api/conversations/${session.id}/turns/${turn.id}/citations/${index}`);
    assert.equal(cited.document.id, id); assert.equal(cited.document.contentRevision, 1);
    assert.equal(cited.document.content, body);
    const location = cited.location ?? cited.capture?.location ?? turn.evidence[index].location;
    assert.ok(location && location.contentRevision === 1, 'Citation carries content revision');
    assert.ok(body.slice(location.start, location.end).includes('电子住宿发票'));
    return { sessionId: session.id, turnId: turn.id, citationIndex: index, location };
  }
  await submit('建立索引');
  await until(async () => (await job())?.state === 'SUCCEEDED', 'initial full index published');
  const initial = await snapshot(), oldBuild = whole(initial);
  async function publications(expected, build) {
    const details = await get(owner, `${base}/documents/${id}`);
    assert.equal(details.publication.buildId, build);
    assert.equal(details.publication.model, 'BAAI/bge-m3');
    assert.equal(details.publication.dimensions, 1024);
    assert.equal(details.publication.contentRevision, 1);
    assert.equal(details.publication.indexedChunks, initial.rows.length);
    assert.equal(details.publication.chunking.algorithm, 'headings-paragraphs-cells-v3');
    assert.equal(details.chunkingMatchesCurrent, true);
    const history = await get(owner, `${base}/documents/${id}/publications`);
    assert.equal(history.items.length, expected);
    assert.equal(history.items.filter(item => item.current).length, 1);
    assert.equal(history.items[0].buildId, build);
    assert.ok(history.items[0].publishedAt);
    assert.equal(JSON.stringify(history).includes('电子住宿发票'), false);
    return history;
  }
  await publications(1, oldBuild);
  assert.equal(initial.staged, 0); const initialJob = await job();
  assert.equal(initialJob.completedChunks, initial.rows.length); await ask();
  passed('真实网页上传、独立审批和长文索引入队；生产分批runner经本机TLS模型契约夹具完整处理，定位与正文V1一致');
  const generations = [oldBuild];
  if (number === 1) {
    await drawer.getByText('当前切分策略', { exact: true }).click();
    await drawer.getByText('按标题、段落、句子和表格单元格边界切分，保留原文位置。', { exact: true }).waitFor();
    const disclosure = drawer.getByRole('button', { name: '索引发布记录', exact: true });
    assert.equal(await disclosure.getAttribute('aria-expanded'), 'false');
    await disclosure.click();
    await drawer.getByText('当前索引', { exact: true }).waitFor();
    await drawer.getByText('BAAI/bge-m3 · 每段最多 240 个字符', { exact: true }).waitFor();
    const publicationsUrl = `**/api/admin/embedding-index/documents/${id}/publications`;
    await page.route(publicationsUrl, route => route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"fixture unavailable"}' }));
    await drawer.getByText('无法读取发布记录，已隐藏旧记录', { exact: true }).waitFor();
    assert.equal(await drawer.getByText('BAAI/bge-m3 · 每段最多 240 个字符', { exact: true }).count(), 0);
    await page.screenshot({ path: path.join(root, 'docs/evidence/', evidencePrefix === 'index-acceptance' ? 'embedding-publication-error.png' : evidencePrefix + '-publication-error.png'), animations: 'disabled' });
    await page.unroute(publicationsUrl);
    await drawer.getByRole('button', { name: /^重\s*试$/ }).click();
    await drawer.getByText('当前索引', { exact: true }).waitFor();
    const deniedHistory = await editor.context.get(`${base}/documents/${id}/publications`);
    assert.equal(deniedHistory.status(), 403);
    const forbidden = await editor.context.post(`${base}/documents/${id}/jobs`, { headers: editor.headers, data: { documentVersion: 2, buildId: oldBuild } });
    assert.equal(forbidden.status(), 403);
    await drawer.getByText(`已发布 ${initial.rows.length}/${initial.rows.length} 段`, { exact: true }).waitFor();
    await page.screenshot({ path: path.join(root, 'docs/evidence/', evidencePrefix + '-1-desktop.png'), animations: 'disabled' });
    // Inspect the actual conversation citation through the normal reading UI.
    const chat = await openUi(editorName, password); chat.on('pageerror', error => errors.push(error.message));
    await chat.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '知识问答', exact: true }).click();
    await chat.getByRole('button', { name: '长文检索验收', exact: true }).first().click();
    await chat.getByRole('button', { name: '长文索引验收', exact: true }).first().click();
    const reader = chat.getByRole('dialog', { name: '引用原文', exact: true });
    await reader.waitFor(); await reader.getByText(/内容版本 V1/).waitFor();
    await chat.screenshot({ path: path.join(root, 'docs/evidence/', evidencePrefix + '-1-reader.png'), animations: 'disabled' });
    passed('TC-024-01：相关块实际检索及引用阅读，连续原文映射、Unicode边界、内容版本和权限均核对');
  } else if (number === 2) {
    await control('fail-second-batch'); await submit('重建索引');
    await until(async () => (await job())?.state === 'RETRY_WAIT', 'second batch fails');
    const failed = await job(), partial = await snapshot();
    await publications(1, oldBuild);
    assert.equal(failed.completedChunks, 32); assert.equal(partial.staged, 32); whole(partial, oldBuild);
    await ask(); // Query embedding remains healthy; retrieval must still use the old published vector index.
    await drawer.getByText(`已暂存 32/${initial.rows.length} 段`, { exact: true }).waitFor();
    await page.screenshot({ path: path.join(root, 'docs/evidence/', evidencePrefix + '-2-retry.png'), animations: 'disabled' });
    const stateBefore = await get(owner, fixture + '/state');
    const duplicate = await (await change(owner, 'post', `${base}/documents/${id}/jobs`, { documentVersion: 2, buildId: oldBuild })).json();
    assert.equal(duplicate.runId, failed.runId);
    await control('release'); await until(async () => (await job())?.state === 'SUCCEEDED', 'checkpoint resumed');
    const final = await snapshot(), next = whole(final); assert.notEqual(next, oldBuild); generations.push(next);
    await publications(2, next);
    assert.equal(final.rows.length, initial.rows.length); assert.equal(final.staged, 0);
    const finished = await job(); assert.equal(finished.runId, failed.runId); assert.equal(finished.attempts, 2);
    const stateAfter = await get(owner, fixture + '/state');
    assert.equal(stateAfter.indexCalls - stateBefore.indexCalls, 1, 'Resume only the incomplete last batch');
    await ask(); passed('TC-024-02：第二批真实TLS 503，旧索引仍可语义检索，32段不半发布，重复提交去重，同代际只补最后一批');
  } else {
    await control('hold-second-batch'); await submit('重建索引');
    await until(async () => (await get(owner, fixture + '/state')).holding, 'last model batch held');
    const observations = []; const first = await snapshot(); whole(first, oldBuild); observations.push(first.rows[0].buildId);
    assert.equal(first.staged, 32); await ask();
    // Start concurrent reads before releasing the final batch; each SQL snapshot must be a complete generation.
    const reads = Array.from({ length: 12 }, async () => {
      const value = await snapshot(); return { build: whole(value), count: value.rows.length };
    });
    await control('release'); for (const value of await Promise.all(reads)) { assert.equal(value.count, initial.rows.length); observations.push(value.build); }
    await until(async () => (await job())?.state === 'SUCCEEDED', 'atomic swap completes');
    const final = await snapshot(), next = whole(final); assert.notEqual(next, oldBuild); generations.push(next); observations.push(next);
    await publications(2, next);
    assert.ok(observations.every(build => build === oldBuild || build === next));
    assert.equal(final.staged, 0); await ask();
    await page.setViewportSize({ width: 390, height: 844 });
    await drawer.getByRole('button', { name: '索引发布记录', exact: true }).click();
    await drawer.getByText('当前索引', { exact: true }).scrollIntoViewIfNeeded();
    await drawer.getByText(`已发布 ${initial.rows.length}/${initial.rows.length} 段`, { exact: true }).waitFor();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth + 1), false);
    await page.screenshot({ path: path.join(root, 'docs/evidence/', evidencePrefix + '-3-mobile.png'), animations: 'disabled' });
    passed('TC-024-03：末批响应延迟时旧代际可检索，并发读取只见完整旧／新代际，所有段编号／正文版本／维度一致，手机无横向溢出');
  }
  assert.deepEqual(errors, []); const adapter = await get(owner, fixture + '/state');
  assert.ok(adapter.batchSizes.every(size => size >= 1 && size <= 32));
  passed('实际HTTP鉴权、CSRF、后台分批执行及模型JSON解码；无外部模型调用和浏览器异常');
  const hash = file => crypto.createHash('sha256').update(fs.readFileSync(path.join(root, file))).digest('hex');
  report(evidencePrefix + '-' + number, { formalCase: `TC-024-0${number}`, isolatedInitialSnapshot: true,
    schemaVersion: adapter.schemaVersion, publicationRecordsChecked: true, fixture: 'D_LONG: Chinese text and emoji, two index generations for cases 2 and 3',
    indexGenerations: generations, documentChunks: initial.rows.length, sourceSha256: crypto.createHash('sha256').update(body).digest('hex'),
    model: 'local deterministic TLS embedding contract fixture, 1024 dimensions; answer mock-v1',
    worker: 'production EmbeddingJobRunner on isolated scheduled executor; other schedulers disabled',
    adapter, browserErrors: 0, realModelCalls: false, modelQualityEvaluated: false,
    backendAdapterSha256: hash('backend/src/main/java/cn/zhixu/knowledge/model/SiliconFlowEmbedding.java'),
    searchSourceSha256: hash('backend/src/main/java/cn/zhixu/knowledge/search/FulltextSearchService.java'),
    applicationEntry: 'real HTTP 8081 and browser 5174', requirements: ['REQ-024'],
    limitations: ['Local model deployment and model quality are not validated.', 'Model migration and configurable semantic splitting remain pending.'] });
  if (number === 1 && process.env.INDEX_SNAPSHOT_E2E === '1') {
    try {
      await require('./embedding-snapshot-e2e.cjs')({ owner, editor, page, drawer, id, library, oldBuild });
    } catch (error) {
      await page.screenshot({ path: path.join(root, '.local/embedding-snapshot-failure.png'), animations: 'disabled' });
      throw error;
    }
  }
  if (number === 1 && process.env.INDEX_MIGRATION_E2E === '1') {
    try {
      await require('./embedding-migration-e2e.cjs')({ owner, editor, page, drawer, id, library });
    } catch (error) {
      await page.screenshot({ path: path.join(root, '.local/embedding-migration-failure.png'), animations: 'disabled' });
      console.log('Migration failure state:', await drawer.innerText());
      console.log('Migration accessibility state:', await drawer.ariaSnapshot());
      throw error;
    }
  }
  if (number === 1 && process.env.INDEX_TARGET_E2E === '1') {
    try { await require('./embedding-target-jobs-e2e.cjs')({ owner, editor, page, drawer, id, library }); }
    catch(error) { await page.screenshot({path:path.join(root,'.local/embedding-target-failure.png'),animations:'disabled'}); console.log(await drawer.innerText()); throw error; }
  }
  if (number === 1 && process.env.INDEX_LIBRARY_E2E === '1') {
    try { await require('./embedding-library-switch-e2e.cjs')({owner,editor,page,drawer,id,library}); }
    catch(error){await page.screenshot({path:path.join(root,'.local/embedding-library-failure.png'),animations:'disabled'});console.log(await drawer.innerText());throw error;}
  }
  if (number === 1 && process.env.INDEX_LIBRARY_SNAPSHOT_E2E === '1') {
    try {
      await require('./embedding-library-snapshots-e2e.cjs')({ owner, editor, page, drawer, id, library });
    } catch (error) {
      await page.screenshot({ path: path.join(root, '.local/embedding-library-snapshots-failure.png'), animations: 'disabled' });
      throw error;
    }
  }
  if (number === 1 && process.env.INDEX_MIGRATION_BUILD_LIBRARY) {
    try {
      await require('./embedding-alternate-build-e2e.cjs')({ owner, editor, page, drawer, id, library, ask });
    } catch (error) {
      await page.screenshot({ path: path.join(root, '.local/embedding-alternate-build-failure.png'), animations: 'disabled' });
      throw error;
    }
  }
}
run(main, 'index-acceptance-' + number);
