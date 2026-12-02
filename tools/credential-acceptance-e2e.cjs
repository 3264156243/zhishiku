const { randomUUID } = require('node:crypto');
const { assert, fs, path, root, password, setup, get, change, upload, openUi, passed, report, run } =
  require('./governance-e2e-support.cjs');

const management = '/api/api-credentials';
const open = '/api/open/v1';
const cases = {};
const secrets = [];

function settings(name, scopes, libraryIds) {
  return { name, scopes, libraryIds, expiresAt: new Date(Date.now() + 3600000).toISOString() };
}

async function issue(actor, name, scopes, libraryIds) {
  const issued = await (await change(actor, 'post', management, settings(name, scopes, libraryIds))).json();
  secrets.push(issued.secret);
  return issued;
}

async function revoke(actor, credential) {
  await change(actor, 'post', management + '/' + credential.id + '/revoke', { version: credential.version });
}

function request(ctx, key, route) {
  return ctx.owner.context.get(open + route, { headers: { Authorization: 'Bearer ' + key } });
}

async function v1(response, expected) {
  assert.equal(response.status(), expected, response.url());
  const body = await response.json();
  assert.equal(body.apiVersion, 'v1');
  return body;
}

async function audit(ctx, credential) {
  return (await get(ctx.owner, '/api/admin/audit')).filter(row => row.resourceId === credential.id);
}

function noSecrets(value) {
  const text = typeof value === 'string' ? value : JSON.stringify(value);
  for (const key of secrets) assert.ok(!text.includes(key) && !text.includes(key.slice(36)),
    'Credential material appeared in a checked surface');
}

async function navigate(page) {
  await page.getByText('管理与更多', { exact: true }).click();
  await page.getByRole('button', { name: 'API 凭据', exact: true }).click();
}

async function createAndRead() {
  const id = 'TC-067-01';
  const ctx = await setup('accept06701');
  const document = await upload(ctx.editor, ctx.owner, ctx.library, '合成凭据可读资料');
  const page = await openUi(ctx.editorName, password);
  await navigate(page);
  await page.getByRole('button', { name: '创建凭据', exact: true }).click();
  await page.getByLabel('凭据名称', { exact: true }).fill(id);
  await page.getByRole('combobox', { name: '允许访问的知识库', exact: true }).click();
  await page.getByText('提醒策略验证库', { exact: true }).last().click();
  await page.getByLabel('凭据名称', { exact: true }).click();
  for (const label of ['查看知识库', '读取文档']) await page.getByLabel(label, { exact: true }).check();
  const response = page.waitForResponse(r => r.url().endsWith(management) && r.request().method() === 'POST');
  await page.getByRole('button', { name: '创建并显示密钥', exact: true }).click();
  const result = await response;
  assert.equal(result.status(), 200);
  const issued = await result.json();
  secrets.push(issued.secret);
  const full = page.getByLabel('本次生成的完整密钥', { exact: true });
  await full.waitFor();
  assert.ok((await full.inputValue()) === issued.secret, 'Created key did not match the one-time display');
  await page.getByRole('button', { name: '已保存，关闭窗口', exact: true }).click();
  await page.getByRole('button', { name: '已保存并关闭', exact: true }).click();
  await full.waitFor({ state: 'hidden' });

  const apiLibrary = await v1(await request(ctx, issued.secret, '/libraries'), 200);
  assert.deepEqual(apiLibrary.data.map(item => item.id), [ctx.library]);
  const detail = await v1(await request(ctx, issued.secret, '/libraries/' + ctx.library + '/documents/' + document), 200);
  assert.equal(detail.data.id, document);
  assert.equal((await request(ctx, issued.secret, '/search?libraryId=' + ctx.library + '&q=test')).status(), 403);
  await page.reload();
  await navigate(page);
  await page.getByText(issued.credential.maskedKey, { exact: true }).waitFor();
  noSecrets(await page.locator('body').innerText());
  noSecrets(await page.evaluate(() => JSON.stringify({ ...localStorage, ...sessionStorage })));
  assert.equal(await full.count(), 0);
  const listed = await get(ctx.editor, management);
  noSecrets(listed);
  assert.deepEqual([...listed[0].scopes].sort(), ['DOCUMENT_READ','LIBRARY_READ']);
  await page.screenshot({ path: path.join(root, 'docs/evidence/credential-acceptance-masked.png'), animations: 'disabled' });
  const events = await audit(ctx, issued.credential);
  noSecrets(events);
  for (const action of ['API_CREDENTIAL_CREATED','API_V1_LIBRARIES_READ','API_V1_DOCUMENT_READ'])
    assert.ok(events.some(row => row.action === action), action);
  await revoke(ctx.editor, issued.credential);
  cases[id] = { allowedLibraryCount: 1, libraryStatus: 200, documentStatus: 200, ungrantedSearchStatus: 403, maskedAfterReload: true };
  passed(id + ' 只读凭据查询A库成功，未授权检索返回403，重进管理页只显示掩码');
}

async function restrictedAccess() {
  const id = 'TC-067-02';
  const ctx = await setup('accept06702');
  const other = (await (await change(ctx.owner, 'post', '/api/libraries', { name: '凭据验收B库', description: '' })).json()).id;
  await change(ctx.owner, 'put', '/api/libraries/' + other + '/members', { userId: ctx.editorId, role: 'EDITOR' });
  const document = await upload(ctx.editor, ctx.owner, other, '合成隔离正文');
  const reading = await issue(ctx.editor, id, ['DOCUMENT_READ'], [ctx.library]);
  const post = key => ctx.owner.context.post(open + '/libraries/' + ctx.library + '/documents', {
    headers: { Authorization: 'Bearer ' + key, 'Idempotency-Key': randomUUID() },
    multipart: { file: { name: '拒绝写入.txt', mimeType: 'text/plain', buffer: Buffer.from('合成拒绝写入正文') } },
  });
  assert.equal((await post(reading.secret)).status(), 403);
  const foreign = await v1(await request(ctx, reading.secret, '/libraries/' + other + '/documents/' + document), 404);
  const absent = await v1(await request(ctx, reading.secret, '/libraries/' + ctx.library + '/documents/9223372036854775807'), 404);
  assert.deepEqual(foreign, absent);
  const writing = await issue(ctx.editor, id + '写入', ['DOCUMENT_UPLOAD'], [ctx.library]);
  await change(ctx.owner, 'put', '/api/libraries/' + ctx.library + '/members', { userId: ctx.editorId, role: 'READER' });
  assert.equal((await post(writing.secret)).status(), 403);
  assert.deepEqual(await get(ctx.editor, '/api/libraries/' + ctx.library + '/documents'), []);
  for (const entry of [reading, writing]) {
    assert.ok(!(await audit(ctx, entry.credential)).some(row => row.action === 'API_V1_DOCUMENT_WRITTEN'));
    await revoke(ctx.editor, entry.credential);
  }
  cases[id] = { readOnlyUploadStatus: 403, crossLibraryStatus: 404, uploadAfterEditRemovalStatus: 403 };
  passed(id + ' 只读凭据无法上传，跨库返回404，写入作用域也不能替代账号编辑权限');
}

async function rotateAndRevoke() {
  const id = 'TC-067-03';
  const ctx = await setup('accept06703');
  const document = await upload(ctx.editor, ctx.owner, ctx.library, '合成轮换资料');
  const current = await issue(ctx.editor, id, ['DOCUMENT_READ','SEARCH'], [ctx.library]);
  const doc = '/libraries/' + ctx.library + '/documents/' + document;
  const query = '/search?libraryId=' + ctx.library + '&q=' + encodeURIComponent('合成轮换资料') + '&mode=exact';
  assert.equal((await request(ctx, current.secret, doc)).status(), 200);
  assert.equal((await request(ctx, current.secret, query)).status(), 200);
  const next = await (await change(ctx.editor, 'post', management + '/' + current.credential.id + '/rotate', {
    ...settings(id, ['SEARCH'], [ctx.library]), version: current.credential.version,
  })).json();
  secrets.push(next.secret);
  assert.equal(next.credential.id, current.credential.id);
  assert.equal(next.credential.version, current.credential.version + 1);
  assert.equal((await request(ctx, current.secret, query)).status(), 401);
  assert.equal((await request(ctx, next.secret, doc)).status(), 403);
  assert.deepEqual((await v1(await request(ctx, next.secret, query), 200)).data.items.map(item => item.id), [document]);
  await revoke(ctx.editor, next.credential);
  for (const key of [current.secret, next.secret]) assert.equal((await request(ctx, key, query)).status(), 401);
  const events = await audit(ctx, current.credential);
  noSecrets(events);
  for (const action of ['API_CREDENTIAL_ROTATED','API_CREDENTIAL_REVOKED','API_V1_SEARCH'])
    assert.ok(events.some(row => row.action === action), action);
  const listed = await get(ctx.editor, management);
  assert.equal(listed.find(item => item.id === current.credential.id).state, 'REVOKED');
  noSecrets(listed);
  const logfileNames = ['e2e-backend.log','e2e-backend-error.log','e2e-frontend.log','e2e-frontend-error.log'];
  for (const file of logfileNames) noSecrets(fs.readFileSync(path.join(root, '.local', file), 'utf8'));
  cases[id] = { oldAfterRotationStatus: 401, newReadStatus: 403, newSearchStatus: 200, bothAfterRevocationStatus: 401, logsChecked: logfileNames.length };
  passed(id + ' 轮换后旧密钥失效，新密钥按缩小范围生效，撤销后两把密钥均失效，审计和服务日志无密钥正文');
}

async function main() {
  try {
    await createAndRead();
    await restrictedAccess();
    await rotateAndRevoke();
    report('credential-acceptance', { cases, fixtureIsolation: 'fresh library, account and credential per case' });
  } catch (failure) {
    // Avoid screenshotting a one-time secret dialog if an assertion fails.
    let message = String(failure.stack || failure);
    for (const key of secrets) message = message.replaceAll(key, '[redacted]').replaceAll(key.slice(36), '[redacted]');
    console.error(message);
    process.exitCode = 1;
  }
}

run(main, 'credential-acceptance');
