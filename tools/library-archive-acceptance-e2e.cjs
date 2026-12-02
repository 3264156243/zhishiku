const { createHash } = require('node:crypto');
const { fs, path, root, assert, setup, upload, openUi, get, change, until, passed, report, run } =
  require('./governance-e2e-support.cjs');

const body = Buffer.from('完整分片测试资料，用于验证归档期间不丢失上传进度。', 'utf8');
const hash = bytes => createHash('sha256').update(bytes).digest('hex');

async function main() {
  const { owner, editor, editorId, library } = await setup('library_archive');
  const entry = async id => (await get(owner, '/api/libraries')).find(row => row.id === id);
  const list = id => get(owner, `/api/libraries/${id}/documents`);
  const lifecycle = (id, action, version) => owner.context.post(`/api/libraries/${id}/lifecycle`, {
    headers: owner.headers, data: { action, version },
  });
  async function newLibrary(name) {
    const row = await (await change(owner, 'post', '/api/libraries', { name, description: '隔离验收资料' })).json();
    await change(owner, 'put', `/api/libraries/${row.id}/members`, { userId: editorId, role: 'EDITOR', canDownload: true });
    return row.id;
  }
  async function multipart(id, filename, buffer) {
    return editor.context.post(`/api/libraries/${id}/documents`, {
      headers: editor.headers, multipart: { file: { name: filename, mimeType: 'application/octet-stream', buffer } },
    });
  }
  async function stagedUpload(id, filename, bytes) {
    const digest = hash(bytes);
    const session = await (await change(editor, 'post', `/api/libraries/${id}/uploads`, {
      filename, byteSize: bytes.length, sha256: digest,
    })).json();
    assert.equal(session.chunkCount, 1);
    const chunk = await editor.context.put(`/api/uploads/${session.id}/chunks/0`, {
      headers: { ...editor.headers, 'X-Chunk-SHA256': digest, 'Content-Type': 'application/octet-stream' }, data: bytes,
    });
    assert.equal(chunk.status(), 200);
    return session;
  }
  const finish = session => editor.context.post(`/api/uploads/${session.id}/complete`, { headers: editor.headers });
  async function blocked(response) {
    assert.equal(response.status(), 409);
    assert.match((await response.json()).message, /归档|只读/);
  }

  const baseline = await upload(editor, owner, library, '归档前已发布资料');
  const existing = await get(editor, `/api/documents/${baseline}`);
  const libraryName = (await entry(library)).name;
  const page = await openUi();
  await page.getByRole('button', { name: '知识库', exact: true }).click();
  await page.getByRole('button', { name: new RegExp(libraryName) }).click();
  async function selectLifecycle(label) {
    await page.getByRole('button', { name: '知识库设置', exact: true }).click();
    await page.getByRole('menuitem', { name: label, exact: true }).click();
    await page.getByRole('dialog').getByRole('button', { name: /^确\s*认$/ }).click();
  }
  await selectLifecycle('归档为只读');
  await page.getByText('已归档，只读', { exact: true }).waitFor();
  assert.deepEqual(await get(editor, `/api/documents/${baseline}`), existing);
  const search = await get(editor, `/api/search/fulltext?mode=exact&libraryId=${library}&q=${encodeURIComponent('归档前已发布资料')}`);
  assert.deepEqual(search.items.map(item => item.id), [baseline]);
  await selectLifecycle('恢复活动状态');
  await page.getByText('已归档，只读', { exact: true }).waitFor({ state: 'hidden' });
  assert.equal((await entry(library)).state, 'ACTIVE');
  const afterRestore = await multipart(library, '恢复后可上传.txt', body);
  assert.equal(afterRestore.status(), 200);
  const audit = await get(owner, '/api/admin/audit');
  assert.ok(audit.some(row => row.action === 'LIBRARY_ARCHIVE' && row.resourceId === String(library)));
  assert.ok(audit.some(row => row.action === 'LIBRARY_ACTIVATE' && row.resourceId === String(library)));
  passed('TC-014-01 页面归档后依授权读取并搜索已发布资料，恢复后可上传且两次操作均留审计');

  const blockedLibrary = await newLibrary('归档写入阻断验证库');
  const submission = await multipart(blockedLibrary, '等待审核.txt', Buffer.from('归档期间禁止发布'));
  assert.equal(submission.status(), 200);
  const { id: pending } = await submission.json();
  await change(editor, 'post', `/api/documents/${pending}/transition`, { version: 0, action: 'submit' });
  const waiting = await get(owner, `/api/documents/${pending}`);
  const staged = await stagedUpload(blockedLibrary, '待合并.txt', body);
  const before = await entry(blockedLibrary);
  assert.equal((await lifecycle(blockedLibrary, 'archive', before.version)).status(), 200);
  await blocked(await multipart(blockedLibrary, '禁止上传.txt', Buffer.from('必须拒绝')));
  await blocked(await owner.context.post(`/api/documents/${pending}/transition`, {
    headers: owner.headers, data: { version: waiting.version, action: 'approve' },
  }));
  await blocked(await finish(staged));
  const frozen = await get(owner, `/api/documents/${pending}`);
  assert.equal(frozen.status, waiting.status);
  assert.equal(frozen.version, waiting.version);
  assert.equal((await list(blockedLibrary)).length, 1);
  assert.equal((await entry(blockedLibrary)).reservedBytes, before.reservedBytes);
  assert.deepEqual((await get(editor, `/api/uploads/${staged.id}`)).received, [0]);
  passed('TC-014-02 归档后新上传、合并及审核发布均返回明确的409；待审状态与原分片保留');

  const concurrent = await newLibrary('归档上传并发验证库');
  const pdf = fs.readFileSync(path.join(root, '.local', 'parser-fixtures', '文字.pdf'));
  const split = await stagedUpload(concurrent, '归档并发资料.pdf', pdf);
  const observed = await entry(concurrent);
  const [archiveResult, completion] = await Promise.all([
    lifecycle(concurrent, 'archive', observed.version), finish(split),
  ]);
  assert.ok([200, 409].includes(archiveResult.status()));
  assert.ok([200, 409].includes(completion.status()));
  assert.ok(archiveResult.ok() || completion.ok());
  if (!archiveResult.ok()) {
    assert.equal(completion.status(), 200);
    assert.equal((await lifecycle(concurrent, 'archive', (await entry(concurrent)).version)).status(), 200);
  }
  assert.equal((await entry(concurrent)).state, 'ARCHIVED');
  const parked = await get(editor, `/api/uploads/${split.id}`);
  assert.equal(parked.state, completion.ok() ? 'COMPLETED' : 'OPEN');
  if (!completion.ok()) {
    await blocked(completion);
    assert.deepEqual(parked.received, [0]);
  }
  assert.ok((await list(concurrent)).every(row => row.status !== 'PUBLISHED'));
  assert.ok((await get(owner, '/api/tasks')).filter(row => row.libraryId === concurrent).every(row => row.state !== 'RUNNING'));
  assert.equal((await lifecycle(concurrent, 'activate', (await entry(concurrent)).version)).status(), 200);
  const resumed = await finish(split);
  assert.equal(resumed.status(), 200);
  const { id: merged } = await resumed.json();
  if (completion.ok()) assert.equal((await completion.json()).id, merged);
  await until(async () => (await get(editor, `/api/documents/${merged}`)).parseState === 'READY', 'resumed PDF parsing');
  const rows = await list(concurrent);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].status, 'DRAFT');
  assert.equal((await entry(concurrent)).reservedBytes, 0);
  passed('TC-014-03 归档与上传完成并发保持事务一致；恢复后仅一份资料完成解析，状态为草稿');
  report('library-archive-acceptance', { browser: 'Microsoft Edge', database: 'MySQL 8',
    race: { archiveStatus: archiveResult.status(), uploadStatus: completion.status() },
    cases: ['TC-014-01', 'TC-014-02', 'TC-014-03'],
  });
}

run(main, 'library-archive-acceptance');