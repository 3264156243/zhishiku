const { assert, password, setup, upload, openUi, get, change, until, passed, report, run, path, root } =
  require('./governance-e2e-support.cjs');

async function main() {
  const { owner, editor, editorName, library } = await setup('search_workspace');
  const title = '差旅申请操作指引';
  const doc = await upload(editor, owner, library, title);
  await change(editor, 'post', '/api/search/history', { query: '办公报销', mode: 'exact', libraryIds: [library] });
  const page = await openUi(editorName, password);
  const pageErrors = [];
  page.on('pageerror', error => pageErrors.push(error.message));
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '搜索资料', exact: true }).click();
  const input = page.getByLabel('搜索关键词', { exact: true });
  const history = page.getByRole('dialog', { name: '最近搜索', exact: true });
  const suggestions = page.getByRole('dialog', { name: '搜索匹配建议', exact: true });
  await input.focus();
  const prior = history.getByRole('button', { name: '再次搜索：办公报销' });
  await prior.waitFor();
  await input.press('ArrowDown');
  await until(() => prior.evaluate(node => node === document.activeElement), 'history keyboard navigation');
  await prior.press('Escape');
  await history.waitFor({ state: 'hidden' });
  assert.ok(await input.evaluate(node => node === document.activeElement));
  passed('聚焦异步读取本人历史，方向键选中，Esc 关闭并恢复输入焦点');

  await input.fill('差旅申请');
  const match = suggestions.getByRole('button', { name: '建议搜索：' + title });
  await match.waitFor();
  await match.click();
  await suggestions.waitFor({ state: 'hidden' });
  await page.getByRole('article', { name: title, exact: true }).waitFor();
  assert.equal(await input.inputValue(), title);
  assert.ok((await get(editor, '/api/search/history')).some(row => row.query === title && row.mode === 'exact'));
  await page.locator('.search-input .ant-input-clear-icon').click();
  await history.getByRole('button', { name: '再次搜索：' + title, exact: true }).waitFor();
  passed('实时标题匹配使用真实授权接口，选择建议执行精确搜索并保存历史');

  let delayed = false;
  await page.route('**/api/search/suggestions?**', async route => {
    const query = new URL(route.request().url()).searchParams.get('q');
    if (query === '旧请求') {
      delayed = true;
      await new Promise(resolve => setTimeout(resolve, 900));
      await route.fulfill({ json: [{ query: '不应显示的旧建议' }] }).catch(() => {});
    } else if (query === '故障请求') {
      await route.fulfill({ status: 503, json: { message: '合成网络故障' } });
    } else await route.continue();
  });
  await input.fill('旧请求');
  await until(async () => delayed, 'old request in flight');
  await input.fill('差旅申请');
  await match.waitFor();
  await new Promise(resolve => setTimeout(resolve, 1000));
  assert.equal(await suggestions.getByText('不应显示的旧建议').count(), 0);
  await input.fill('故障请求');
  await suggestions.getByText('匹配建议加载失败，可直接搜索', { exact: true }).waitFor();
  assert.equal(await match.count(), 0);
  await input.fill(title);
  await match.waitFor();
  passed('延迟旧请求无法覆盖新建议，读取故障隐藏旧内容，重新输入后恢复');

  await input.fill('');
  await history.getByRole('button', { name: '再次搜索：办公报销' }).waitFor();
  const pageRequests = [];
  page.on('request', request => {
    if (request.url().includes('/api/search/suggestions')) pageRequests.push(request.url());
  });
  await input.dispatchEvent('compositionstart');
  await input.fill('中文输入未完成');
  await new Promise(resolve => setTimeout(resolve, 450));
  assert.equal(pageRequests.length, 0);
  await input.dispatchEvent('compositionend');
  await until(async () => pageRequests.length > 0, 'query after composition');
  await input.fill('');
  await history.getByRole('button', { name: '删除搜索：办公报销' }).click();
  await prior.waitFor({ state: 'hidden' });
  assert.ok(!(await get(editor, '/api/search/history')).some(row => row.query === '办公报销'));
  await history.getByRole('button', { name: '清空搜索历史', exact: true }).click();
  await page.getByRole('dialog', { name: '清空自己的全部搜索历史？' }).getByRole('button', { name: '清空历史', exact: true }).click();
  await input.focus();
  await history.getByText('还没有搜索历史', { exact: true }).waitFor();
  passed('中文组合输入期间暂停建议请求，删除与清空历史均持久化');

  await input.fill(title);
  await input.press('Enter');
  await page.getByRole('article', { name: title, exact: true }).waitFor();
  await page.getByRole('button', { name: '收藏：' + title, exact: true }).click();
  await page.getByRole('button', { name: '我的收藏', exact: true }).click();
  const favorites = page.getByRole('dialog', { name: '我的收藏', exact: true });
  await favorites.getByRole('button', { name: '查看收藏：' + title, exact: true }).waitFor();
  await favorites.locator('.ant-drawer-close').click();
  await favorites.waitFor({ state: 'hidden' });
  await input.fill('差旅申请');
  await match.waitFor();
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  const mobile = await suggestions.boundingBox();
  assert.ok(mobile && mobile.x >= 0 && mobile.x + mobile.width <= 391);
  await page.screenshot({ path: path.join(root, '.local/search-workspace-mobile.png') });
  await page.setViewportSize({ width: 1440, height: 1000 });
  const desktopBox = await page.locator('.search-input').boundingBox();
  const popupBox = await suggestions.boundingBox();
  assert.ok(desktopBox && popupBox && Math.abs(desktopBox.width - popupBox.width) <= 2);
  await page.screenshot({ path: path.join(root, '.local/search-workspace-desktop.png') });
  await page.getByRole('button', { name: '切换外观', exact: true }).click();
  await page.getByRole('menuitem', { name: '深色', exact: true }).click();
  await page.getByRole('menu').waitFor({ state: 'hidden' });
  await input.focus();
  await match.waitFor();
  assert.equal(await page.locator('html').getAttribute('data-theme'), 'dark');
  await page.screenshot({ path: path.join(root, '.local/search-workspace-dark.png'), animations: 'disabled' });
  passed('收藏通过独立侧面板读取，390px 搜索浮层保持在视口内');

  const state = await get(owner, '/api/documents/' + doc);
  await change(owner, 'put', '/api/documents/' + doc + '/access',
    { restricted: true, userIds: [(await get(owner, '/api/auth/me')).id], version: state.version });
  await match.waitFor({ state: 'hidden' });
  await suggestions.getByText('暂无标题匹配，按回车搜索正文').waitFor();
  assert.deepEqual(pageErrors, []);
  passed('资料撤权后正在展示的匹配被重新验证并移除，无前端运行时异常');
  report('search-workspace', { viewport: [1440, 1000, 390, 844], lateResponse: 'synthetic browser delay', scope: 'development regression' });
}

run(main, 'search-workspace');
