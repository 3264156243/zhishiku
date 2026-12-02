const { assert, password, login, openUi, get, change, upload, until, passed, report, run, path, root, config } =
  require('./governance-e2e-support.cjs');

async function main() {
  const admin = await login('admin', config['knowledge.bootstrap.password']);
  const administratorId = (await get(admin, '/api/auth/me')).id;
  const identities = {};
  for (const [username, displayName] of [['qa_offboarding_source', '离职员工甲'], ['qa_offboarding_next', '接任员工乙']]) {
    await change(admin, 'post', '/api/admin/users', { username, displayName, password });
    const actor = await login(username, password), person = await get(actor, '/api/auth/me');
    identities[username] = { ...actor, ...person };
  }
  const source = identities.qa_offboarding_source, successor = identities.qa_offboarding_next;
  async function library(name) {
    const row = await (await change(source, 'post', '/api/libraries', { name, description: '离职交接隔离验收' })).json();
    await change(source, 'put', `/api/libraries/${row.id}/members`, { userId: administratorId, role: 'REVIEWER', canDownload: true });
    return row.id;
  }
  const a = await library('明确交接的知识库'), b = await library('未选择的知识库');
  const document = await upload(source, admin, a, '已交接的公开制度');
  const restricted = await upload(source, admin, a, '仍受白名单限制的资料');
  const otherDocument = await upload(source, admin, b, '未交接的资料');
  await change(source, 'put', `/api/documents/${restricted}/access`, { restricted: true, userIds: [source.id], version: 2 });
  const note = await (await change(source, 'post', '/api/notes', { title: '个人笔记不交接', content: '原账号个人内容', version: 0 })).json();
  const conversation = await (await change(source, 'post', '/api/conversations', { libraryId: a, title: '原账号的个人会话' })).json();
  const issued = await (await change(source, 'post', '/api/api-credentials', {
    name: '离职前凭据', scopes: ['LIBRARY_READ', 'DOCUMENT_READ'], libraryIds: [a], expiresAt: new Date(Date.now() + 86400000).toISOString(),
  })).json();
  assert.equal((await source.context.get('/api/open/v1/libraries', { headers: { Authorization: 'Bearer ' + issued.secret } })).status(), 200);

  const page = await openUi(), errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.locator('.nav-secondary > summary').click();
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '账号管理', exact: true }).click();
  await page.getByRole('row').filter({ hasText: source.username }).getByRole('button', { name: '离职交接', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '离职交接 · 离职员工甲', exact: true });
  const picker = dialog.getByRole('combobox', { name: '接任账号', exact: true });
  await picker.focus(); await picker.press('ArrowDown');
  await page.locator('.ant-select-dropdown:visible').getByText(`接任员工乙 / ${successor.username}`, { exact: true }).click();
  await dialog.getByRole('checkbox', { name: '交接知识库：明确交接的知识库', exact: true }).check();
  async function stable(width, height) {
    let previous = '', count = 0;
    await until(async () => {
      const box = await dialog.boundingBox();
      if (!box || box.x < 0 || box.y < 0 || box.x + box.width > width + 1 || box.y + box.height > height + 1) { count = 0; return false; }
      const current = JSON.stringify([box.x, box.y, box.width, box.height].map(value => Math.round(value * 100) / 100));
      count = previous === current ? count + 1 : 1; previous = current;
      return count >= 3;
    }, 'offboarding dialog within viewport');
  }
  await page.setViewportSize({ width: 390, height: 844 }); await stable(390, 844);
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, 'docs/evidence/offboarding-mobile.png'), fullPage: true });
  await page.setViewportSize({ width: 1440, height: 1000 }); await stable(1440, 1000);
  await page.screenshot({ path: path.join(root, 'docs/evidence/offboarding-desktop.png'), fullPage: true });
  await dialog.getByRole('button', { name: /交接并停用/ }).click();
  const confirmation = page.getByRole('dialog', { name: '确认交接并停用原账号？', exact: true });
  const route = `/api/admin/users/${source.id}/offboarding`;
  const requested = page.waitForRequest(request => new URL(request.url()).pathname === route && request.method() === 'POST');
  const completed = page.waitForResponse(response => new URL(response.url()).pathname === route && response.request().method() === 'POST');
  await confirmation.getByRole('button', { name: /确认交接并停用/ }).click();
  const body = (await requested).postDataJSON();
  const duplicateCall = admin.context.post(route, { headers: admin.headers, data: body });
  const response = await completed;
  assert.equal(response.status(), 200);
  const original = await response.json();
  const duplicate = await duplicateCall;
  assert.equal(duplicate.status(), 200);
  const repeated = await duplicate.json();
  assert.equal(Number(original.replayed) + Number(repeated.replayed), 1);
  await dialog.waitFor({ state: 'hidden' });
  const current = (await get(admin, '/api/admin/users')).find(user => user.id === source.id);
  assert.equal(current.enabled, false);
  assert.equal((await get(successor, `/api/documents/${document}`)).authorId, source.id);
  assert.equal((await successor.context.get(`/api/documents/${restricted}`)).status(), 404);
  assert.equal((await successor.context.get(`/api/documents/${otherDocument}`)).status(), 404);
  assert.equal((await successor.context.get(`/api/notes/${note.id}`)).status(), 404);
  assert.equal((await successor.context.get(`/api/conversations/${conversation.id}`)).status(), 404);
  assert.equal((await source.context.get('/api/auth/me')).status(), 401);
  const members = await get(admin, `/api/libraries/${a}/members`);
  assert.equal(members.find(user => user.userId === successor.id).memberRole, 'OWNER');
  assert.ok(!members.some(user => user.userId === source.id));
  passed('TC-004-01 页面停用原账号并只交接勾选的活动库，接任人能读公开资料，未选库、受限文档、个人笔记和会话不增加访问权，历史作者保留');

  const anonymousCsrf = await get(source, '/api/auth/csrf');
  const anonymousHeaders = { [anonymousCsrf.headerName]: anonymousCsrf.token };
  const deniedDownload = await source.context.post(`/api/documents/${document}/download`, { headers: anonymousHeaders });
  assert.equal(deniedDownload.status(), 401);
  const deniedQuestion = await source.context.post(`/api/conversations/${conversation.id}/turns`, { headers: anonymousHeaders, data: { version: 0, requestId: crypto.randomUUID(), question: '继续问答' } });
  assert.equal(deniedQuestion.status(), 401);
  assert.equal((await source.context.get('/api/open/v1/libraries', { headers: { Authorization: 'Bearer ' + issued.secret } })).status(), 401);
  const audit = await get(admin, '/api/admin/audit');
  assert.ok(audit.some(row => row.action === 'ACCOUNT_OFFBOARDED' && row.resourceId.startsWith(source.id + ':' + successor.id + ':')));
  assert.ok((await get(admin, '/api/admin/users')).some(user => user.id === source.id && user.username === source.username));
  passed('TC-004-02 停用后旧网页会话不能下载或继续问答，旧Bearer凭据失效，原账号标识和交接审计保留');

  const replay = await (await change(admin, 'post', route, body)).json();
  assert.equal(replay.replayed, true); assert.deepEqual(replay.libraryIds, [a]);
  const events = await get(admin, '/api/admin/audit');
  assert.equal(events.filter(row => row.action === 'ACCOUNT_OFFBOARDED' && row.resourceId.endsWith(body.requestId)).length, 1);
  assert.equal(events.filter(row => row.action === 'LIBRARY_OWNER_TRANSFERRED' && row.resourceId === a + ':' + successor.id).length, 1);
  const unchanged = await get(admin, `/api/admin/users/${source.id}/offboarding`);
  assert.deepEqual(unchanged.libraries.map(row => row.id), [b]);
  const wrongBody = { ...body, libraries: [{ id: b, version: 0 }] };
  const conflict = await admin.context.post(route, { headers: admin.headers, data: wrongBody });
  assert.equal(conflict.status(), 409);
  assert.deepEqual(errors, []);
  passed('TC-004-03 交接过程中并发重复提交和完成后重放只执行一次，同一请求号更换范围返回409，未选库负责人不变且审计仅一条');
  report('offboarding-acceptance', {
    browser: 'Microsoft Edge', database: 'MySQL 8', cases: ['TC-004-01', 'TC-004-02', 'TC-004-03'],
    scope: 'active library ownership handover only; restricted documents receive no new authorization and personal assets are retained; no in-flight stream interruption test',
    physicalDeviceTested: false,
  });
}

run(main, 'offboarding-acceptance');
