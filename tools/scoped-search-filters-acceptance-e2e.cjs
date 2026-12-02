const { assert, password, setup, login, openUi, get, change, until, passed, report, run, root, path } =
  require('./governance-e2e-support.cjs');
const { spawnSync } = require('child_process');

async function main() {
  const { owner, editor, editorId, library: a } = await setup('scoped_filters');
  const b = (await (await change(owner, 'post', '/api/libraries', { name: '筛选验收B库', description: '隔离验收' })).json()).id;
  await change(owner, 'put', `/api/libraries/${b}/members`, { userId: editorId, role: 'EDITOR' });
  const actors = {};
  for (const [suffix, displayName, role] of [['reader', '筛选验收读者', 'READER'], ['second', '筛选验收第二上传人', 'EDITOR']]) {
    const username = 'qa_scoped_filters_' + suffix;
    await change(owner, 'post', '/api/admin/users', { username, displayName, password });
    const id = (await get(owner, '/api/admin/users')).find(user => user.username === username).id;
    for (const library of [a, b]) await change(owner, 'put', `/api/libraries/${library}/members`, { userId: id, role });
    actors[suffix] = { ...(await login(username, password)), id, username };
  }
  const page = await openUi(actors.reader.username, password);
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '搜索资料', exact: true }).click();
  const boundary = await page.evaluate(() => ({
    from: new Date('2026-06-01T00:00:00').toISOString(),
    before: new Date('2026-06-03T00:00:00').toISOString(),
  }));
  const start = Date.parse(boundary.from), end = Date.parse(boundary.before);
  const dates = [start, start, start + 3600000, end - 1, end, start, start + 7200000, end - 1, start + 500, end];
  const docs = [], folders = {}, tags = {};
  for (const library of [a, b]) {
    folders[library] = (await (await change(owner, 'post', `/api/libraries/${library}/folders`, { name: '目标目录', version: 0 })).json()).id;
    tags[library] = (await (await change(owner, 'post', `/api/libraries/${library}/tags`, { name: '目标标签', version: 0 })).json()).id;
  }
  for (let i = 0; i < 10; i++) {
    const library = i < 5 ? a : b;
    const writer = [1, 4, 6, 8].includes(i) ? actors.second : editor;
    const ext = [0, 1, 3, 5, 6].includes(i) ? 'md' : 'txt';
    const title = '筛选验收资料' + String(i).padStart(2, '0');
    const uploaded = await writer.context.post(`/api/libraries/${library}/documents`, {
      headers: writer.headers, multipart: { file: { name: title + '.' + ext, mimeType: 'text/plain', buffer: Buffer.from(title + '正文') } },
    });
    assert.equal(uploaded.status(), 200);
    const id = (await uploaded.json()).id;
    await change(writer, 'post', `/api/documents/${id}/transition`, { action: 'submit', version: 0 });
    await change(owner, 'post', `/api/documents/${id}/transition`, { action: 'approve', version: 1 });
    const current = await get(owner, `/api/documents/${id}/organization`);
    await change(owner, 'put', `/api/documents/${id}/organization`, {
      folderId: i % 5 < 3 ? folders[library] : null, tagIds: [0, 2, 5, 6].includes(i) ? [tags[library]] : [], version: current.version,
    });
    docs.push({ id, title, at: new Date(dates[i]).toISOString() });
  }
  const seeded = spawnSync('py', ['-3.13', '-X', 'utf8', path.join(root, 'tools/set-search-filter-fixture.py')], {
    input: JSON.stringify(docs), encoding: 'utf8', windowsHide: true,
  });
  assert.equal(seeded.status, 0, 'dedicated timestamp fixture: ' + seeded.stderr);
  const libraryNames = (await get(actors.reader, '/api/libraries')).filter(row => [a, b].includes(row.id)).sort((x, y) => x.id - y.id).map(row => row.name);
  async function select(name, text) {
    const target = page.getByRole('combobox', { name, exact: true });
    await target.focus();
    await target.press('ArrowDown');
    await page.locator('.ant-select-dropdown:visible').getByText(text, { exact: true }).click();
    await target.press('Escape');
  }
  async function visibleTitles(expected) {
    await page.getByText(`找到 ${expected.length} 份资料`, { exact: true }).waitFor();
    await until(async () => JSON.stringify(await page.locator('.search-result').evaluateAll(nodes => nodes.map(node => node.getAttribute('aria-label')))) === JSON.stringify(expected), 'filtered result titles');
  }
  const term = '筛选验收资料';
  await select('搜索知识库', libraryNames[0]);
  await page.getByRole('button', { name: /高级筛选/ }).click();
  await page.getByText('精确包含', { exact: true }).click();
  await select('搜索目录', '目标目录');
  await select('搜索标签', '目标标签');
  await select('搜索文件类型', 'MD');
  await select('搜索上传人', '专项编辑');
  await select('搜索排序', '最近更新优先');
  await page.getByLabel('更新起始日', { exact: true }).fill('2026-06-01');
  await page.getByLabel('更新结束日', { exact: true }).fill('2026-06-02');
  await page.getByRole('dialog', { name: '高级筛选', exact: true }).getByRole('button', { name: '完成筛选', exact: true }).click();
  await page.getByRole('dialog', { name: '高级筛选', exact: true }).waitFor({ state: 'hidden' });
  await page.getByLabel('搜索关键词', { exact: true }).fill(term);
  await page.getByRole('button', { name: '搜索', exact: true }).click();
  await visibleTitles([docs[0].title]);
  await page.getByRole('button', { name: '清除筛选条件', exact: true }).first().click();
  for (const name of libraryNames) await select('搜索知识库', name);
  await page.getByRole('button', { name: /高级筛选/ }).click();
  await page.getByText('精确包含', { exact: true }).click();
  await select('搜索文件类型', 'MD');
  await select('搜索上传人', '专项编辑');
  await select('搜索排序', '最近更新优先');
  await page.getByLabel('更新起始日', { exact: true }).fill('2026-06-01');
  await page.getByLabel('更新结束日', { exact: true }).fill('2026-06-02');
  await page.getByRole('dialog', { name: '高级筛选', exact: true }).getByRole('button', { name: '完成筛选', exact: true }).click();
  await page.getByRole('dialog', { name: '高级筛选', exact: true }).waitFor({ state: 'hidden' });
  await visibleTitles([docs[3].title, docs[5].title, docs[0].title]);
  await page.screenshot({ path: path.join(root, 'docs/evidence/scoped-search-filters-desktop.png'), fullPage: true });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, 'docs/evidence/scoped-search-filters-mobile.png'), fullPage: true });
  passed('TC-033-01 两库10份资料中，单库目录标签与文件类型上传人日期排序组合正确，多库附加筛选只返回符合全部条件的三份资料');

  await change(owner, 'delete', `/api/libraries/${b}/members/${actors.reader.id}`);
  for (const route of ['/api/search/fulltext?q=' + encodeURIComponent(term) + '&mode=exact', '/api/search/authors?includeInactive=false']) {
    const response = await actors.reader.context.get(route + '&libraryIds=' + a + ',' + b);
    assert.equal(response.status(), 404);
    const text = await response.text();
    assert.ok(!text.includes(docs[5].title) && !text.includes('筛选验收第二上传人'));
    assert.ok(!text.includes('"total"'));
  }
  await page.getByText('所选知识库的访问范围已变化，请重新选择搜索范围', { exact: true }).waitFor();
  assert.equal(await page.locator('.search-result').count(), 0);
  assert.equal((await get(actors.reader, `/api/search/fulltext?q=${encodeURIComponent(term)}&mode=exact&libraryId=${a}`)).total, 5);
  passed('TC-033-02 撤回B库权限后，多库检索和上传人接口返回404且不含内容或统计，页面隐藏旧结果，A库仍可独立搜索');

  await change(owner, 'put', `/api/libraries/${b}/members`, { userId: actors.reader.id, role: 'READER' });
  const params = new URLSearchParams({ q: term, mode: 'exact', libraryIds: a + ',' + b, updatedFrom: boundary.from, updatedBefore: boundary.before, sort: 'updated-asc', pageSize: '2' });
  const found = [];
  for (let pageNumber = 1; pageNumber <= 4; pageNumber++) {
    params.set('page', String(pageNumber));
    const result = await get(actors.reader, '/api/search/fulltext?' + params);
    assert.equal(result.total, 8);
    found.push(...result.items.map(item => item.id));
  }
  const expected = docs.filter((_, i) => ![4, 9].includes(i)).sort((x, y) => Date.parse(x.at) - Date.parse(y.at) || y.id - x.id).map(row => row.id);
  assert.deepEqual(found, expected);
  assert.equal(new Set(found).size, 8);
  params.set('page', '1');
  assert.deepEqual((await get(actors.reader, '/api/search/fulltext?' + params)).items.map(item => item.id), expected.slice(0, 2));
  params.set('sort', 'relevance');
  assert.deepEqual((await get(actors.reader, '/api/search/fulltext?' + params)).items.map(item => item.id), [...expected].sort((x, y) => y - x).slice(0, 2));
  assert.deepEqual(errors, []);
  passed('TC-033-03 日期包含起止日并排除次日零点，相同更新时间以ID倒序稳定分页，八份结果无遗漏重复，相关度相同时次序稳定');
  report('scoped-search-filters-acceptance', {
    browser: 'Microsoft Edge', database: 'MySQL 8', documents: 10,
    cases: ['TC-033-01', 'TC-033-02', 'TC-033-03'], dateBoundary: boundary,
    scope: 'isolated synthetic documents, desktop and 390px viewport; no physical phone',
  });
}

run(main, 'scoped-search-filters-acceptance');
