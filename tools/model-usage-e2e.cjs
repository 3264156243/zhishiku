const { fs, path, root, config, password, assert, get, change, until, setup, upload, openUi, passed, report, run } = require('./governance-e2e-support.cjs');
const base = '/api/admin/model-usage';
async function main() {
  const { owner, editor, editorName, editorId, library } = await setup('usage');
  await upload(editor, owner, library, '差旅用量机密');
  const from = new Date(Date.now() - 86400000).toISOString();
  const untilTime = new Date(Date.now() + 86400000).toISOString();
  const query = '?' + new URLSearchParams({ from, until: untilTime, userId: String(editorId), size: '50' });
  const quotaPath = `${base}/accounts/${editorId}/quota`;
  assert.equal((await editor.context.get(base + query)).status(), 403);
  assert.equal((await editor.context.get(quotaPath)).status(), 403);
  assert.equal((await owner.context.put(quotaPath, { data: { version: 0, monthlyTokens: 10000, maxConcurrent: 2 } })).status(), 403);
  assert.equal((await owner.context.put(quotaPath, { headers: owner.headers, data: { version: 0, monthlyTokens: '10000', maxConcurrent: 2 } })).status(), 400);
  passed('普通成员无法读取企业用量和配额，配额修改校验安全令牌及严格数值类型');

  const conversation = await (await change(editor, 'post', '/api/conversations', { libraryId: library, title: '个人私密问答' })).json();
  let version = 0;
  let firstKey;
  for (let i = 0; i < 12; i++) {
    const requestId = crypto.randomUUID(); if (i === 0) firstKey = requestId;
    await change(editor, 'post', `/api/conversations/${conversation.id}/turns`, { version: version++, requestId, question: '差旅' });
  }
  await change(editor, 'post', `/api/conversations/${conversation.id}/turns`, { version: 0, requestId: firstKey, question: '差旅' });
  await change(editor, 'post', `/api/conversations/${conversation.id}/turns`, { version: version++, requestId: crypto.randomUUID(), question: '无关航海' });
  let data = await get(owner, base + query);
  assert.equal(data.summary.calls, 12); assert.equal(data.summary.simulatedCalls, 12);
  assert.equal(data.summary.inputTokens, null); assert.equal(data.summary.reportedCalls, 0);
  assert.equal(data.items.length, 12);
  for (const forbidden of ['机密', '个人私密问答', 'question', 'answer', 'conversationId', 'requestKey']) assert.ok(!JSON.stringify(data).includes(forbidden));
  passed('实际问答产生12条模拟调用，重复提交和无证据问答不增加调用，Token保持未知且台账不含正文');

  const page = await openUi(), errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('button', { name: '模型调用与用量', exact: true }).click();
  await page.getByLabel('模型用量汇总', { exact: true }).waitFor();
  assert.equal(await page.locator('.model-usage-records .ant-list-item').count(), 10);
  await page.getByRole('button', { name: '更早调用', exact: true }).click();
  await until(async () => await page.locator('.model-usage-records .ant-list-item').count() === 2, 'older ledger page');
  await page.getByRole('button', { name: '最新调用', exact: true }).click();
  await until(async () => await page.locator('.model-usage-records .ant-list-item').count() === 10, 'latest ledger page');
  passed('管理员页面展示模拟与提供方用量，调用明细可按游标分页且汇总保持完整筛选范围');

  await page.getByLabel('设置配额的账号 ID', { exact: true }).fill(String(editorId));
  await page.getByRole('button', { name: '读取账号配额', exact: true }).click();
  await page.getByRole('button', { name: '修改账号配额', exact: true }).click();
  const monthly = page.getByRole('spinbutton', { name: '每月 Token 额度', exact: true });
  const concurrent = page.getByRole('spinbutton', { name: '同时处理的调用上限', exact: true });
  await monthly.fill('10000'); await concurrent.fill('2');
  await page.getByRole('button', { name: '保存账号配额', exact: true }).click();
  await monthly.waitFor({ state: 'hidden' });
  let quota = await get(owner, quotaPath);
  assert.equal(quota.monthlyTokens, 10000); assert.equal(quota.maxConcurrent, 2);
  assert.equal(quota.timeZone, 'Asia/Shanghai'); assert.equal(quota.accountedTokens, '0');
  passed('页面可保存指定账号月度额度和并发上限，上海自然月生效，模拟调用不扣Token');

  await page.getByRole('button', { name: '修改账号配额', exact: true }).click();
  await monthly.fill('15000');
  await change(owner, 'put', quotaPath, { version: quota.version, monthlyTokens: 25000, maxConcurrent: 3 });
  await page.getByRole('button', { name: '保存账号配额', exact: true }).click();
  await page.getByText('配额已被其他窗口修改，请加载最新配额后重新编辑', { exact: true }).waitFor();
  assert.equal(await monthly.inputValue(), '15000');
  await page.getByRole('button', { name: '加载最新配额', exact: true }).click();
  assert.equal(await monthly.inputValue(), '25000');
  await monthly.fill('10000'); await concurrent.fill('2');
  await page.getByRole('button', { name: '保存账号配额', exact: true }).click();
  await monthly.waitFor({ state: 'hidden' });
  quota = await get(owner, quotaPath); assert.equal(quota.version, 3); assert.equal(quota.monthlyTokens, 10000);
  passed('多窗口配额冲突保留本地输入，显式加载最新版本后保存，避免覆盖他人修改');

  await page.getByRole('button', { name: '修改账号配额', exact: true }).click();
  await monthly.fill('12000');
  const quotaFailure = route => route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"quota fixture unavailable"}' });
  await page.route('**/api/admin/model-usage/accounts/*/quota', quotaFailure);
  await page.getByText('账号配额读取失败，旧内容已隐藏', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await monthly.count(), 0);
  assert.ok(await page.getByRole('button', { name: '保存账号配额', exact: true }).isDisabled());
  await page.unroute('**/api/admin/model-usage/accounts/*/quota', quotaFailure);
  await page.getByRole('button', { name: '重试当前账号配额', exact: true }).click();
  await monthly.waitFor(); assert.equal(await monthly.inputValue(), '12000');
  await page.getByRole('button', { name: /^取\s*消$/ }).click();
  await page.getByRole('button', { name: '放弃修改', exact: true }).click();
  await monthly.waitFor({ state: 'hidden' });
  assert.equal((await get(owner, quotaPath)).monthlyTokens, 10000);
  passed('配额读取失败隐藏正在编辑的旧值并禁止提交，恢复读取保留草稿，放弃修改保留已保存额度');

  await page.getByLabel('账号 ID', { exact: true }).fill(String(editorId));
  await page.getByLabel('知识库 ID', { exact: true }).fill(String(library + 1));
  await page.getByRole('button', { name: '筛选调用记录', exact: true }).click();
  await page.getByText('当前筛选范围没有调用记录', { exact: true }).waitFor();
  await page.getByLabel('知识库 ID', { exact: true }).fill(String(library));
  await page.getByRole('button', { name: '筛选调用记录', exact: true }).click();
  await until(async () => await page.locator('.model-usage-records .ant-list-item').count() === 10, 'filtered ledger');
  passed('账号与知识库组合筛选生效，空结果和恢复筛选均显示实际数据');

  const fail = route => route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"fixture unavailable"}' });
  await page.route('**/api/admin/model-usage?*', fail);
  await page.getByText('用量读取失败，旧记录已隐藏', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await page.locator('.model-usage-records').count(), 0);
  assert.equal(await page.getByLabel('模型用量汇总', { exact: true }).count(), 0);
  await page.unroute('**/api/admin/model-usage?*', fail);
  await page.getByRole('button', { name: '重试读取用量', exact: true }).click();
  await page.getByLabel('模型用量汇总', { exact: true }).waitFor();
  passed('用量读取故障隐藏旧明细和汇总，重试重新获取服务器数据');

  assert.equal((await owner.context.get(`/api/conversations/${conversation.id}`)).status(), 404);
  const callsBefore = (await get(owner, base + query)).summary.calls;
  await change(editor, 'post', `/api/conversations/${conversation.id}/turns`, { version: version++, requestId: crypto.randomUUID(), question: '差旅' });
  assert.equal((await get(owner, base + query)).summary.calls, callsBefore + 1);
  assert.equal((await get(owner, quotaPath)).accountedTokens, '0');
  passed('设置配额后正常问答继续运行并计数，管理员仍无法读取个人会话');

  await until(async () => await page.locator('.ant-message-notice').count() === 0, 'notices settled');
  await page.getByRole('button', { name: '刷新用量', exact: true }).click();
  await page.screenshot({ path: path.join(root, 'docs/evidence/model-usage-desktop.png'), fullPage: true });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.locator('.model-usage-page').screenshot({ path: path.join(root, 'docs/evidence/model-usage-mobile.png') });
  assert.deepEqual(errors, []);
  passed('桌面及390px界面无横向溢出，配额、筛选、汇总与明细可访问');

  fs.writeFileSync(path.join(root, '.local/model-usage-fixture.json'), JSON.stringify({ schema: 'zhixu_security_test',
    adminPassword: config['knowledge.bootstrap.password'], userName: editorName, userPassword: password,
    userId: editorId, library, conversation: conversation.id, query,
    expectedUsage: await get(owner, base + query), expectedQuota: await get(owner, quotaPath),
    expectedConversation: await get(editor, `/api/conversations/${conversation.id}`),
  }));
  report('model-usage');
}
run(main, 'model-usage');
