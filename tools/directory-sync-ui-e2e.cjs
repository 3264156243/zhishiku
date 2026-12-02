const { assert, config, password, login, openUi, get, change, until, stableDrawer, passed, report, run, path, root } =
  require('./governance-e2e-support.cjs');

const endpoint = '/api/admin/directory-sync';

async function main() {
  const admin = await login('admin', config['knowledge.bootstrap.password']);
  const page = await openUi();
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  const openButton = page.getByRole('button', { name: '目录同步', exact: true });
  await openOrganization();
  await openButton.click();
  const drawer = page.getByRole('dialog', { name: '目录同步' });
  const button = name => drawer.getByRole('button', { name, exact: true });
  const commit = drawer.getByRole('region', { name: '当前批次' }).getByRole('button', { name: '提交同步', exact: true });
  const state = label => drawer.getByText(label, { exact: true }).first();

  async function openOrganization() {
    await page.locator('.nav-secondary > summary').click();
    await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '组织架构', exact: true }).click();
  }
  async function start(to, count) {
    await button('新建同步批次').click();
    await drawer.getByLabel('终点游标').fill(String(to));
    await drawer.getByLabel('整批人数').fill(String(count));
    await button('创建批次').click();
    await state('等待分页').waitFor();
  }
  const select = (expected, number, last, changes) =>
    drawer.getByLabel('选择页码为 ' + expected + ' 的 JSON 文件').setInputFiles({
      name: 'page.json',
      mimeType: 'application/json',
      buffer: Buffer.from(JSON.stringify({ number, last, changes })),
    });
  const record = {
    externalId: 'qa-sync-ui-1', revision: 1, action: 'UPSERT',
    username: 'qa_sync_ui', displayName: '目录页面测试人员', departmentCode: 'sync-ui-dept',
  };
  const confirm = async name => {
    const dialog = page.getByRole('dialog', { name: /提交目录同步批次|标记批次不完整/ });
    await dialog.getByRole('button', { name, exact: true }).click();
    await dialog.waitFor({ state: 'hidden' });
  };

  await start(1, 2);
  await select(0, 1, false, [record]);
  await state('请选择页码为 0 的目录分页').waitFor();
  assert.ok(await button('暂存本页').isDisabled());
  await select(0, 0, false, [record]);
  await button('暂存本页').click();
  await drawer.getByLabel('选择页码为 1 的 JSON 文件').waitFor();
  await until(() => drawer.evaluate(element => element.contains(document.activeElement)), 'drawer focus restored');
  await page.keyboard.press('Escape');
  await drawer.waitFor({ state: 'hidden' });
  await openButton.click();
  await drawer.getByLabel('选择页码为 1 的 JSON 文件').waitFor();
  assert.equal((await get(admin, endpoint)).cursor, 0);
  assert.ok(!(await get(admin, '/api/admin/users')).some(user => user.username === record.username));
  passed('拒绝错页，关闭重开后读取服务器已暂存进度，缺页不写入账号');

  await button('标记不完整').click();
  await confirm('清除暂存分页');
  await state('批次不完整').waitFor();
  await start(1, 1);
  await select(0, 0, true, [record]);
  await button('暂存本页').click();
  await state('待提交').waitFor();
  await commit.click();
  await confirm('提交同步');
  await state('目录记录引用的本地部门不存在').waitFor();
  const before = await get(admin, endpoint);
  assert.equal(before.cursor, 0);
  assert.equal(before.recent[0].state, 'READY');
  passed('中断后从原游标补跑，提交错误可见，待提交批次保留');

  await change(admin, 'post', '/api/admin/departments', { code: record.departmentCode, name: '同步页面测试部门' });
  await commit.click();
  await confirm('提交同步');
  await state('已提交').waitFor();
  const after = await get(admin, endpoint);
  assert.equal(after.cursor, 1);
  assert.equal(after.recent[0].id, before.recent[0].id);
  assert.equal(after.recent[0].appliedPeople, 1);
  const users = (await get(admin, '/api/admin/users')).filter(user => user.username === record.username);
  assert.equal(users.length, 1);
  assert.equal(users[0].enabled, false);
  const committed = drawer.getByRole('button', { name: /游标 0 至 1.*已提交/ }).first();
  await committed.click();
  await state('生效 1 条 · 跳过 0 条').waitFor();
  assert.equal(await drawer.getByText(record.displayName).count(), 0);
  passed('修复部门后原批次重试成功，历史可展开且只显示批次汇总');
  await drawer.screenshot({ path: path.join(root, '.local/directory-sync-ui-desktop.png') });

  await page.setViewportSize({ width: 390, height: 844 });
  const mobile = await stableDrawer(page.locator('.ant-drawer').filter({ has: drawer }), 390, 844);
  assert.ok(await drawer.locator('.ant-drawer-body').evaluate(body => body.scrollWidth <= body.clientWidth));
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  assert.deepEqual(errors, []);
  await drawer.screenshot({ path: path.join(root, '.local/directory-sync-ui-mobile.png') });
  passed('390px 抽屉和页面无水平溢出且无运行时异常');

  await change(admin, 'post', '/api/admin/users', { username: 'qa_sync_ui_viewer', displayName: '同步页面普通用户', password });
  const viewer = await openUi('qa_sync_ui_viewer', password);
  await until(async () => await viewer.getByRole('navigation', { name: '主导航' }).isVisible(), 'ordinary user login');
  assert.equal(await viewer.getByRole('button', { name: '组织架构', exact: true }).count(), 0);
  assert.equal(await viewer.getByRole('button', { name: '目录同步', exact: true }).count(), 0);
  assert.equal((await viewer.request.get(new URL(endpoint, viewer.url()).href)).status(), 403);
  passed('普通成员没有同步入口，后端拒绝读同步批次');
  report('directory-sync-ui', { mobile });
}

run(main, 'directory-sync-ui');
