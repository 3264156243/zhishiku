const { randomUUID } = require('node:crypto');
const { fs, path, root, assert, password, setup, upload, login, get, change, openUi, until, passed, report, run } = require('./governance-e2e-support.cjs');

async function main() {
  const { owner, editor, editorName, library } = await setup('conversation_export');
  const source = await upload(editor, owner, library, '差旅导出依据');
  await change(owner, 'post', '/api/admin/users', {
    username: 'qa_export_second', displayName: '其他员工', password,
  });
  const secondId = (await get(owner, '/api/admin/users')).find(user => user.username === 'qa_export_second').id;
  await change(owner, 'put', `/api/libraries/${library}/members`, { userId: secondId, role: 'READER', canDownload: true });
  const second = await login('qa_export_second', password);
  const files = () => ['test-storage', 'conversation-export-runtime-temp'].flatMap(name =>
    fs.readdirSync(path.join(root, '.local', name), { recursive: true }).sort().map(item => name + '/' + item));

  async function prepare(title) {
    const created = await (await change(editor, 'post', '/api/conversations', { libraryId: library, title })).json();
    let version = created.version, detail;
    for (const question of ['差旅', '导出依据']) {
      detail = await (await change(editor, 'post', `/api/conversations/${created.id}/turns`, {
        version, requestId: randomUUID(), question,
      })).json();
      version = detail.conversation.version;
    }
    assert.equal(detail.turns.length, 2);
    assert.equal(detail.turns[0].evidence[0].documentId, source);
    return { detail, id: created.id, version, url: `/api/conversations/${created.id}` };
  }
  const auditCount = async (id) => (await get(owner, '/api/admin/audit')).filter(entry =>
    entry.action === 'CONVERSATION_EXPORTED' && entry.resourceId.startsWith(id + ':')).length;
  async function openConversation(page, title) {
    await page.getByRole('button', { name: '知识问答', exact: true }).click();
    await page.getByRole('button', { name: title, exact: true }).click();
    await page.getByRole('heading', { name: title, exact: true }).waitFor();
  }
  async function conversationAction(page, name) {
    await page.getByRole('button', { name: '会话操作', exact: true }).click();
    await page.getByRole('menuitem', { name, exact: true }).click();
  }

  const main = await prepare('正常用例未更名');
  const page = await openUi(editorName, password);
  await openConversation(page, '正常用例未更名');
  await conversationAction(page, '重命名会话');
  await page.getByLabel('会话名称', { exact: true }).fill('报销问答验收记录');
  await page.getByRole('button', { name: '保存名称', exact: true }).click();
  await page.getByRole('button', { name: '报销问答验收记录', exact: true }).waitFor();
  await page.getByRole('dialog', { name: '重命名会话', exact: true }).waitFor({ state: 'hidden' });
  await conversationAction(page, '归档会话');
  await until(async () => await page.getByLabel('问题或检索关键词', { exact: true }).isDisabled(), 'archived');
  assert.ok(await page.getByLabel('问题或检索关键词', { exact: true }).isDisabled());
  await conversationAction(page, '恢复会话');
  await until(async () => !(await page.getByLabel('问题或检索关键词', { exact: true }).isDisabled()), 'restored');
  const beforeExport = files();
  const output = page.waitForResponse(response => response.url().includes(main.url + '/export?'));
  const nextDownload = page.waitForEvent('download');
  await conversationAction(page, '导出会话');
  const response = await output;
  assert.equal(response.status(), 200);
  assert.equal(response.headers()['cache-control'], 'no-store');
  const attachment = await nextDownload;
  const markdown = fs.readFileSync(await attachment.path(), 'utf8');
  assert.ok(attachment.suggestedFilename().endsWith('.md'));
  assert.ok(markdown.includes('报销问答验收记录') && markdown.includes('版本：2'));
  assert.ok(markdown.includes('差旅') && markdown.includes('导出依据'));
  assert.equal((markdown.match(/时间：\d{4}-\d{2}-\d{2}/g) || []).length, 2);
  assert.deepEqual(files(), beforeExport);
  assert.equal(await auditCount(main.id), 1);
  const links = [...markdown.matchAll(/<(https?:\/\/[^>]+#citation=[0-9/]+)>/g)].map(match => match[1]);
  assert.equal(links.length, 2);
  assert.equal(new URL(links[0]).origin, 'http://127.0.0.1:5174');
  await page.goto(links[0]);
  await page.getByRole('heading', { name: '差旅导出依据', exact: true }).waitFor();
  await page.locator('[data-citation-highlight]').waitFor();
  passed('TC-040-01 员工重命名并导出两轮问答，包含时间和来源版本，原文链接可定位，写入一次审计');

  const deniedCase = await prepare('其他员工导出测试');
  const beforeDenial = files();
  const forbidden = await second.context.get(deniedCase.url + '/export?version=' + deniedCase.version);
  assert.equal(forbidden.status(), 404);
  assert.equal(forbidden.headers()['content-disposition'], undefined);
  assert.ok(!(await forbidden.text()).includes('其他员工导出测试'));
  assert.equal(await auditCount(deniedCase.id), 0);
  assert.deepEqual(files(), beforeDenial);
  const wrongAccount = await openUi('qa_export_second', password);
  const wrongLink = new URL(links[0]);
  wrongLink.hash = `citation=${deniedCase.id}/${deniedCase.detail.turns[0].id}/0`;
  await wrongAccount.goto(wrongLink.href);
  await wrongAccount.getByText('引用原文暂不可用，内容已隐藏', { exact: true }).waitFor();
  assert.equal(await wrongAccount.getByRole('heading', { name: '差旅导出依据', exact: true }).count(), 0);
  const original = await get(owner, `/api/documents/${source}`);
  const ownerId = (await get(owner, '/api/auth/me')).id;
  await change(owner, 'put', `/api/documents/${source}/access`, {
    restricted: true, userIds: [ownerId], version: original.version,
  });
  await page.getByText('引用原文暂不可用，内容已隐藏', { exact: true }).waitFor({ timeout: 12000 });
  assert.equal(await page.getByRole('heading', { name: '差旅导出依据', exact: true }).count(), 0);
  await change(owner, 'put', `/api/documents/${source}/access`, {
    restricted: false, userIds: [], version: original.version + 1,
  });
  passed('TC-040-02 同库其他员工得到404，响应无附件，原文链接复验会话归属和来源撤权，未产生文件或成功审计');

  const removal = await prepare('删除后链接测试');
  const existing = await editor.context.get(removal.url + '/export?version=' + removal.version);
  assert.equal(existing.status(), 200);
  const removalLink = new URL(links[0]);
  removalLink.hash = `citation=${removal.id}/${removal.detail.turns[0].id}/0`;
  const removalPage = await openUi(editorName, password);
  await openConversation(removalPage, '删除后链接测试');
  const beforeDeletion = files();
  await conversationAction(removalPage, '删除会话');
  const deleted = removalPage.waitForResponse(response =>
    response.url().endsWith(removal.url) && response.request().method() === 'DELETE');
  await removalPage.getByRole('dialog', { name: '删除这个会话？', exact: true }).getByRole('button', { name: '删除会话', exact: true }).click();
  assert.equal((await deleted).status(), 204);
  for (const endpoint of [removal.url, removal.url + '/export?version=' + removal.version,
    removal.url + '/turns/' + removal.detail.turns[0].id + '/citations/0']) {
    const stale = await editor.context.get(endpoint);
    assert.equal(stale.status(), 404);
    assert.equal(stale.headers()['content-disposition'], undefined);
  }
  await removalPage.goto(removalLink.href);
  await removalPage.getByText('引用原文暂不可用，内容已隐藏', { exact: true }).waitFor();
  assert.deepEqual(files(), beforeDeletion);
  assert.equal(await auditCount(removal.id), 1);
  passed('TC-040-03 删除后旧详情、导出与引用链接均返回404，服务端没有新增临时导出文件');
  report('conversation-export-acceptance', {
    browser: 'Microsoft Edge', database: 'MySQL 8', fixture: 'synthetic',
    cases: ['TC-040-01', 'TC-040-02', 'TC-040-03'],
  });
}

run(main, 'conversation-export-acceptance');
