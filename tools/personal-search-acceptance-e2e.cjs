const { assert, password, setup, upload, login, openUi, get, change, passed, report, run } =
  require('./governance-e2e-support.cjs');

async function main() {
  const { owner, editor, editorId, editorName, library } = await setup('personal_history');
  async function addLibrary(name) {
    const row = await (await change(owner, 'post', '/api/libraries', { name, description: '隔离同步验证' })).json();
    await change(owner, 'put', `/api/libraries/${row.id}/members`, { userId: editorId, role: 'EDITOR', canDownload: true });
    return row.id;
  }
  const second = await addLibrary('个人历史第二库');
  const outside = await addLibrary('本次范围之外');
  const term = '历史同步验证';
  const title = term + '甲';
  const doc = await upload(editor, owner, library, title);
  await upload(editor, owner, second, term + '乙');
  await upload(editor, owner, outside, term + '丙');
  const ownerId = (await get(owner, '/api/auth/me')).id;
  const editorEcho = title + '正文';
  const history = '/api/search/history';
  const favorites = '/api/search/favorites';
  const names = (await get(editor, '/api/libraries')).filter(row => [library, second].includes(row.id)).sort((a, b) => a.id - b.id).map(row => row.name);
  const desktop = await openUi(editorName, password);
  await desktop.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '搜索资料', exact: true }).click();
  const picker = desktop.getByRole('combobox', { name: '搜索知识库', exact: true });
  for (const name of names) {
    if (!(await desktop.locator('.ant-select-dropdown:visible').count())) await picker.click();
    await desktop.locator('.ant-select-dropdown:visible').getByText(name, { exact: true }).click();
  }
  await picker.press('Escape');
  await desktop.getByLabel('搜索关键词', { exact: true }).fill(term);
  const savedSearch = desktop.waitForResponse(r => r.url().endsWith(history) && r.request().method() === 'POST');
  await desktop.getByRole('button', { name: '搜索', exact: true }).click();
  assert.equal((await savedSearch).status(), 204);
  await desktop.getByRole('article', { name: title, exact: true }).waitFor();
  await desktop.getByRole('article', { name: term + '乙', exact: true }).waitFor();
  assert.equal(await desktop.getByRole('article', { name: term + '丙', exact: true }).count(), 0);
  const savedFavorite = desktop.waitForResponse(r => r.url().endsWith(favorites + '/' + doc) && r.request().method() === 'PUT');
  await desktop.getByRole('button', { name: '收藏：' + title, exact: true }).click();
  assert.equal((await savedFavorite).status(), 204);

  const mobile = await openUi(editorName, password);
  await mobile.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '搜索资料', exact: true }).click();
  await mobile.setViewportSize({ width: 390, height: 844 });
  await mobile.getByLabel('搜索关键词', { exact: true }).focus();
  const replay = mobile.getByRole('button', { name: '再次搜索：' + term, exact: true });
  await replay.waitFor();
  await mobile.getByText(names.join('、'), { exact: false }).waitFor();
  const searched = mobile.waitForResponse(r => {
    const u = new URL(r.url());
    return u.pathname === '/api/search/fulltext' && u.searchParams.get('libraryIds') === [library, second].join(',');
  });
  await replay.click();
  assert.equal((await searched).status(), 200);
  await mobile.getByRole('article', { name: term + '乙', exact: true }).waitFor();
  assert.equal(await mobile.getByRole('article', { name: term + '丙', exact: true }).count(), 0);
  const saved = await get(editor, history);
  assert.equal(saved.length, 1);
  assert.deepEqual(saved[0].libraryIds, [library, second]);
  await mobile.getByRole('button', { name: '我的收藏', exact: true }).click();
  await mobile.getByRole('button', { name: '查看收藏：' + title, exact: true }).click();
  await mobile.getByRole('heading', { name: title, exact: true }).waitFor();
  await mobile.getByText(editorEcho, { exact: true }).waitFor();
  await mobile.getByRole('button', { name: '返回资料列表', exact: true }).click();
  passed('TC-034-01 同账号两个独立浏览器会话同步历史和收藏，跨库重放使用原范围，收藏打开授权资料');

  const peer = 'qa_personal_history_peer';
  await change(owner, 'post', '/api/admin/users', { username: peer, displayName: '另一员工', password });
  const peerId = (await get(owner, '/api/admin/users')).find(account => account.username === peer).id;
  await change(owner, 'put', `/api/libraries/${library}/members`, { userId: peerId, role: 'READER' });
  const stranger = await login(peer, password);
  await change(stranger, 'post', history, { query: '另一账号搜索样本', mode: 'exact', libraryId: library });
  const explicit = await stranger.context.get(history + '?userId=' + editorId);
  assert.equal(explicit.status(), 400);
  assert.ok(!(await explicit.text()).includes(term));
  assert.deepEqual((await get(stranger, history)).map(row => row.query), ['另一账号搜索样本']);
  assert.deepEqual(await get(stranger, favorites), []);
  await change(stranger, 'delete', history + '/' + saved[0].id);
  assert.equal((await get(editor, history)).length, 1);
  passed('TC-034-02 拒绝带其他账号的访问参数，历史与收藏隔离，不能删除他人的历史');

  const source = await get(owner, `/api/documents/${doc}`);
  await change(owner, 'put', `/api/documents/${doc}/access`, { restricted: true, userIds: [ownerId], version: source.version });
  assert.equal((await editor.context.get(`/api/documents/${doc}`)).status(), 404);
  assert.deepEqual(await get(editor, favorites), []);
  await mobile.getByRole('button', { name: '我的收藏', exact: true }).click();
  await mobile.getByRole('button', { name: '查看收藏：' + title, exact: true }).waitFor({ state: 'hidden' });
  await mobile.getByRole('dialog', { name: '我的收藏', exact: true }).locator('.ant-drawer-close').click();
  await mobile.locator('.ant-drawer').waitFor({ state: 'hidden' });
  await change(owner, 'delete', `/api/libraries/${second}/members/${editorId}`);
  const protectedScope = (await get(editor, history))[0];
  assert.equal(protectedScope.scopeUnavailable, true);
  assert.deepEqual(protectedScope.libraryIds, []);
  assert.deepEqual(protectedScope.libraryNames, []);
  await mobile.getByLabel('搜索关键词', { exact: true }).fill('');
  await mobile.getByLabel('搜索关键词', { exact: true }).focus();
  await mobile.getByText(/原搜索范围已不可用/).waitFor();
  assert.ok(await replay.isDisabled());
  await mobile.getByRole('button', { name: '清空搜索历史', exact: true }).click();
  await mobile.getByRole('dialog', { name: '清空自己的全部搜索历史？' }).getByRole('button', { name: '清空历史', exact: true }).click();
  await mobile.getByLabel('搜索关键词', { exact: true }).focus();
  await mobile.getByText('还没有搜索历史', { exact: true }).waitFor();
  assert.deepEqual(await get(editor, history), []);
  await desktop.getByLabel('搜索关键词', { exact: true }).fill('');
  await desktop.getByLabel('搜索关键词', { exact: true }).focus();
  await desktop.getByText('还没有搜索历史', { exact: true }).waitFor();
  assert.equal((await get(stranger, history)).length, 1);
  passed('TC-034-03 撤权后收藏和正文不可访问；原搜索范围被隐藏，清空同步到另一会话');
  report('personal-search-acceptance', {
    browser: 'Microsoft Edge', database: 'MySQL 8', sessions: 'desktop and 390px independent browser contexts',
    cases: ['TC-034-01', 'TC-034-02', 'TC-034-03'],
  });
}

run(main, 'personal-search-acceptance');
