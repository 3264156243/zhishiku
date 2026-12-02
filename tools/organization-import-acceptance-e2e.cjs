const { assert, password, login, openUi, get, change, until, passed, report, run, path, root, fs, config } =
  require('./governance-e2e-support.cjs');

async function main() {
  const owner = await login('admin', config['knowledge.bootstrap.password']);
  const page = await openUi();
  const pageErrors = [];
  page.on('pageerror', error => pageErrors.push(error.message));
  const nav = page.getByRole('navigation', { name: '主导航' });
  await page.locator('.nav-secondary > summary').click();
  await nav.getByRole('button', { name: '组织架构', exact: true }).click();
  const departmentCsv = '\uFEFF部门编码,部门名称,上级部门编码\r\nQA_IMPORT_B,导入部门B,QA_IMPORT_A\r\nQA_IMPORT_A,导入部门A,\r\n';
  async function importViaUi(kind, csv) {
    await page.getByRole('button', { name: '批量导入' + kind, exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '批量导入' + kind, exact: true });
    await dialog.getByLabel(kind + 'CSV文件', { exact: true }).setInputFiles({ name: kind + '.csv', mimeType: 'text/csv', buffer: Buffer.from(csv) });
    await dialog.getByRole('button', { name: '校验文件', exact: true }).click();
    return dialog;
  }
  async function stableModal(dialog, width, height) {
    let previous = '', samples = 0;
    await until(async () => {
      const box = await dialog.boundingBox();
      if (!box || box.x < 0 || box.y < 0 || box.x + box.width > width + 1 || box.y + box.height > height + 1) { samples = 0; return false; }
      const current = JSON.stringify([box.x, box.y, box.width, box.height].map(value => Math.round(value * 100) / 100));
      samples = current === previous ? samples + 1 : 1; previous = current;
      return samples >= 3;
    }, 'import modal stable and within viewport');
  }
  const departmentsDialog = await importViaUi('部门', departmentCsv);
  await departmentsDialog.getByText('共2条，可导入2条，错误0条', { exact: true }).waitFor();
  fs.writeFileSync(path.join(root, '.local/organization-import-preview-aria.txt'), await departmentsDialog.ariaSnapshot());
  assert.equal((await get(owner, '/api/admin/departments')).length, 0);
  await departmentsDialog.locator('.ant-modal-footer .ant-btn-primary').click();
  await departmentsDialog.getByText('已导入2条记录', { exact: true }).waitFor();
  await departmentsDialog.getByRole('button', { name: /^关\s*闭$/ }).click();
  const departments = await get(owner, '/api/admin/departments');
  const a = departments.find(row => row.code === 'QA_IMPORT_A'), b = departments.find(row => row.code === 'QA_IMPORT_B');
  assert.equal(b.parentId, a.id);
  const membersCsv = '\uFEFF账号,姓名,部门编码,初始密码\r\nqa_import_alice,导入成员甲,QA_IMPORT_A,' + password + '\r\nqa_import_bob,导入成员乙,QA_IMPORT_B,' + password + '\r\n';
  await nav.getByRole('button', { name: '账号管理', exact: true }).click();
  const membersDialog = await importViaUi('成员', membersCsv);
  await membersDialog.getByText('共2条，可导入2条，错误0条', { exact: true }).waitFor();
  assert.ok(!(await membersDialog.textContent()).includes(password));
  const templateDownload = page.waitForEvent('download');
  await membersDialog.getByRole('button', { name: '下载成员模板', exact: true }).click();
  const downloaded = await templateDownload;
  assert.equal(downloaded.suggestedFilename(), '成员导入模板.csv');
  assert.equal(fs.readFileSync(await downloaded.path(), 'utf8'), '\uFEFF账号,姓名,部门编码,初始密码\r\n');
  await membersDialog.locator('.ant-modal-footer .ant-btn-primary').click();
  await membersDialog.getByText('已导入2条记录', { exact: true }).waitFor();
  await membersDialog.getByRole('button', { name: /^关\s*闭$/ }).click();
  const users = await get(owner, '/api/admin/users');
  const alice = users.find(row => row.username === 'qa_import_alice'), bob = users.find(row => row.username === 'qa_import_bob');
  assert.equal(alice.departmentId, a.id); assert.equal(bob.departmentId, b.id);
  for (const user of [alice, bob]) { assert.equal(user.systemRole, 'USER'); assert.equal(user.mustChangePassword, true); }
  const member = await login('qa_import_alice', password);
  assert.equal((await member.context.get('/api/libraries')).status(), 403);
  assert.equal((await get(member, '/api/auth/me')).departmentId, a.id);
  passed('TC-006-01 逆序部门表导入后层级正确，两位成员准确归属，统计为2条，普通权限且首次登录必须改密，模板为UTF-8 BOM');

  const invalid = '账号,姓名,部门编码,初始密码\nqa_import_alice,不得覆盖,QA_IMPORT_B,' + password + '\nqa_import_missing,错误部门,NO_SUCH_DEPARTMENT,' + password + '\nqa_import_dup,重复一,QA_IMPORT_A,' + password + '\nQA_IMPORT_DUP,重复二,QA_IMPORT_A,' + password + '\nqa_import_valid,合法成员,QA_IMPORT_A,' + password + '\n';
  const invalidDialog = await importViaUi('成员', invalid);
  await invalidDialog.getByText('共5条，可导入1条，错误4条', { exact: true }).waitFor();
  await invalidDialog.getByText('账号已存在，不会覆盖', { exact: true }).waitFor();
  await invalidDialog.getByText('部门编码不存在', { exact: true }).waitFor();
  assert.ok(await invalidDialog.locator('.ant-modal-footer .ant-btn-primary').isDisabled());
  const preview = await owner.context.post('/api/admin/organization/import/members/preview', { headers: owner.headers, multipart: { file: { name: 'invalid.csv', mimeType: 'text/csv', buffer: Buffer.from(invalid) } } });
  assert.equal(preview.status(), 200);
  const checked = await preview.json();
  assert.ok(!JSON.stringify(checked).includes(password));
  assert.deepEqual(checked.rows.map(row => row.row), [2, 3, 4, 5, 6]);
  const forced = await owner.context.post('/api/admin/organization/import/members/commit', { headers: owner.headers, multipart: { file: { name: 'invalid.csv', mimeType: 'text/csv', buffer: Buffer.from(invalid) }, digest: checked.digest } });
  assert.equal(forced.status(), 200); assert.equal((await forced.json()).imported, 0);
  const unchanged = await get(owner, '/api/admin/users');
  assert.ok(!unchanged.some(user => user.username === 'qa_import_valid'));
  assert.equal(unchanged.find(user => user.id === alice.id).displayName, '导入成员甲');
  assert.equal(unchanged.find(user => user.id === alice.id).departmentId, a.id);
  await page.setViewportSize({ width: 390, height: 844 });
  await stableModal(invalidDialog, 390, 844);
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, 'docs/evidence/organization-import-mobile.png'), fullPage: true });
  await page.setViewportSize({ width: 1440, height: 1000 });
  await stableModal(invalidDialog, 1440, 1000);
  await page.screenshot({ path: path.join(root, 'docs/evidence/organization-import-desktop.png'), fullPage: true });
  await invalidDialog.getByRole('button', { name: /^关\s*闭$/ }).click();
  await page.getByRole('button', { name: '关闭并清除', exact: true }).click();
  passed('TC-006-02 重复账号、大小写重复和错误部门逐行报错，含合法行的失败批次也不写入，不覆盖原姓名与部门，结果不回显密码');

  await nav.getByRole('button', { name: '组织架构', exact: true }).click();
  await page.getByRole('row').filter({ hasText: 'QA_IMPORT_A' }).getByRole('button', { name: '编辑', exact: true }).click();
  const edit = page.getByRole('dialog', { name: '编辑部门', exact: true });
  const parent = edit.getByLabel('上级部门', { exact: true });
  await parent.focus(); await parent.press('ArrowDown');
  await page.locator('.ant-select-dropdown:visible').getByText('导入部门B / QA_IMPORT_B', { exact: true }).click();
  await edit.getByRole('button', { name: '保存部门', exact: true }).click();
  await page.getByText('部门不能移动到自身或下级部门', { exact: true }).waitFor();
  assert.ok(await edit.isVisible());
  const after = await get(owner, '/api/admin/departments');
  assert.equal(after.find(row => row.id === a.id).parentId, null);
  assert.equal(after.find(row => row.id === b.id).parentId, a.id);
  assert.equal(after.find(row => row.id === a.id).version, a.version);
  assert.equal(after.find(row => row.id === b.id).version, b.version);
  assert.equal((await get(owner, '/api/admin/users')).find(user => user.id === alice.id).departmentId, a.id);
  await edit.getByRole('button', { name: /^取\s*消$/ }).click();
  assert.deepEqual(pageErrors, []);
  passed('TC-006-03 页面把A移动到子部门B时服务端拒绝，原层级、版本及成员归属保持一致');
  report('organization-import-acceptance', { browser: 'Microsoft Edge', database: 'MySQL 8', cases: ['TC-006-01', 'TC-006-02', 'TC-006-03'], scope: 'synthetic departments and accounts; desktop and 390px viewport, no physical phone' });
}

run(main, 'organization-import-acceptance');
