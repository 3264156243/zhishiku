const { fs, path, root, config, password, assert, get, change, until, setup, upload, openUi, passed, report, run } = require('./governance-e2e-support.cjs');
const base = '/api/admin/model-configuration';
async function main() {
  const { owner, editor, editorName, library } = await setup('configuration');
  for (let n = 1; n <= 6; n++) await upload(editor, owner, library, `差旅配置来源${n}`);
  for (const endpoint of ['', '/capabilities', '/revisions', '/revisions/1'])
    assert.equal((await editor.context.get(base + endpoint)).status(), 403);
  assert.equal((await owner.context.post(base + '/publish', { data: { version: 0 } })).status(), 403);
  const invalid = await owner.context.put(base, { headers: owner.headers, data: { version: 0, parameters: { topK: 51, searchMode: 'fulltext', temperature: 0, contextBudget: 16000 }, changeNote: '' } });
  assert.equal(invalid.status(), 400);
  passed('普通成员不能管理配置，发布要求安全令牌，超出范围的参数被拒绝');

  const conversation = await (await change(editor, 'post', '/api/conversations', { libraryId: library, title: '检索配置绑定' })).json();
  let version = 0;
  async function send(question = '差旅') {
    const detail = await (await change(editor, 'post', `/api/conversations/${conversation.id}/turns`, { version: version++, requestId: crypto.randomUUID(), question })).json();
    return detail.turns.at(-1);
  }
  const builtin = await send();
  assert.equal(builtin.evidence.length, 3);
  assert.equal(builtin.configuration.source, 'BUILTIN');
  const page = await openUi(), errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
  await page.locator('.nav-secondary>summary').click();
  await page.getByRole('button', { name: '检索与模型配置', exact: true }).click();
  const top = page.getByRole('spinbutton', { name: '最多检索资料数', exact: true });
  const budget = page.getByRole('spinbutton', { name: '摘录上下文预算', exact: true });
  const note = page.getByRole('textbox', { name: '配置版本说明', exact: true });
  await top.waitFor();
  assert.equal(await top.inputValue(), '3');
  await page.getByText('使用内置配置', { exact: true }).waitFor();
  passed('管理员配置页面展示内置基线，初始问答实际保留3份授权来源');

  async function save() {
    const before = (await get(owner, base)).version;
    await page.getByRole('button', { name: '保存检索配置草稿', exact: true }).click();
    await until(async () => (await get(owner, base)).version > before, 'configuration saved');
    await until(async () => await page.getByRole('button', { name: '保存检索配置草稿', exact: true }).isDisabled(), 'draft settled');
  }
  async function publish() {
    await page.getByRole('button', { name: '全员发布检索配置', exact: true }).click();
    const confirm = page.getByRole('button', { name: '确认全员发布配置', exact: true });
    await confirm.click(); await confirm.waitFor({ state: 'hidden' });
  }
  await top.fill('1'); await note.fill('单份资料试验配置'); await save();
  assert.equal((await send()).evidence.length, 3);
  assert.equal((await get(owner, base)).publishedRevision, null);
  await publish();
  await page.getByText('全员配置 V1', { exact: true }).waitFor();
  const first = await send();
  assert.equal(first.evidence.length, 1); assert.equal(first.configuration.revision, 1);
  passed('草稿保存继续使用原配置，正式发布后实际按新TopK检索并记录V1');

  await top.fill('5'); await budget.fill('2048'); await note.fill('五份资料与上下文预算'); await save(); await publish();
  await page.getByText('全员配置 V2', { exact: true }).waitFor();
  const second = await send();
  assert.equal(second.configuration.topK, 5);
  assert.ok(second.evidence.length > 0 && second.evidence.length <= 5);
  assert.ok([...JSON.stringify(second.evidence)].length <= 2048);
  await page.getByRole('button', { name: '启用检索配置V1', exact: true }).click();
  const activate = page.getByRole('button', { name: '确认启用检索配置', exact: true });
  await activate.click(); await activate.waitFor({ state: 'hidden' });
  await page.getByText('全员配置 V1', { exact: true }).waitFor();
  assert.equal(await top.inputValue(), '5');
  assert.equal((await send()).configuration.revision, 1);
  const detail = await get(editor, `/api/conversations/${conversation.id}`);
  assert.equal(detail.turns.find(turn => turn.id === second.id).configuration.revision, 2);
  passed('上下文预算限制完整摘录JSON，启用旧配置保留当前草稿和历史问答原版本');

  await note.fill('本窗口未提交说明');
  const remote = await get(owner, base);
  await change(owner, 'put', base, { version: remote.version, parameters: { ...remote.parameters, topK: 4 }, changeNote: '服务器配置说明' });
  await page.getByText('配置已被其他窗口修改，当前草稿已保留', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await note.inputValue(), '本窗口未提交说明');
  assert.ok(await page.getByRole('button', { name: '保存检索配置草稿', exact: true }).isDisabled());
  await page.getByRole('button', { name: '知识库', exact: true }).click();
  await page.getByRole('button', { name: '继续编辑', exact: true }).click();
  await page.getByRole('button', { name: '加载服务器配置', exact: true }).click();
  const load = page.getByRole('button', { name: '确认加载配置', exact: true });
  await load.click(); await load.waitFor({ state: 'hidden' });
  await until(async () => await top.inputValue() === '4', 'server configuration loaded');
  passed('多窗口版本冲突保留草稿并禁止覆盖，离页提示和显式加载服务器配置可用');

  const failure = route => route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"fixture unavailable"}' });
  await page.route('**' + base, failure);
  await page.getByText('检索配置读取失败，旧内容已隐藏', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await top.count(), 0);
  assert.equal(await page.locator('.model-configuration-history').count(), 0);
  await page.unroute('**' + base, failure);
  await page.getByRole('button', { name: '重试检索配置', exact: true }).click(); await top.waitFor();
  passed('配置读取故障隐藏旧草稿和历史，重试后重新读取授权配置');

  let state = await get(owner, base);
  for (let number = 3; number <= 12; number++) {
    state = await (await change(owner, 'put', base, { version: state.version, parameters: { topK: number, searchMode: 'fulltext', temperature: 0.3, contextBudget: 16000 }, changeNote: `配置版本${number}` })).json();
    state = await (await change(owner, 'post', base + '/publish', { version: state.version })).json();
  }
  await page.getByRole('button', { name: '启用检索配置V12', exact: true }).waitFor({ timeout: 15000 });
  await page.getByRole('button', { name: '更多配置', exact: true }).click();
  await page.getByRole('button', { name: '启用检索配置V1', exact: true }).waitFor();
  await page.getByRole('button', { name: '最新配置', exact: true }).click();
  await page.getByRole('button', { name: '启用检索配置V12', exact: true }).waitFor();
  passed('12条完整配置版本可按游标浏览，当前启用标识和历史参数可核对');

  const last = await send(); assert.equal(last.configuration.revision, 12);
  const noEvidence = await send('完全无关航海');
  assert.equal(noEvidence.evidence.length, 0); assert.equal(noEvidence.configuration.revision, 12);
  const exported = await editor.context.get(`/api/conversations/${conversation.id}/export?version=${version}`);
  assert.equal(exported.status(), 200);
  const text = await exported.text();
  assert.ok(text.includes('检索配置：PUBLISHED V12') && !text.includes('fingerprint'));
  assert.equal((await owner.context.get(`/api/conversations/${conversation.id}`)).status(), 404);
  passed('新问答与无证据问答保留配置标识，导出可追溯且管理员无个人会话旁路');

  await until(async () => await page.locator('.ant-message-notice').count() === 0, 'messages settled');
  await page.screenshot({ path: path.join(root, 'docs/evidence/model-configuration-desktop.png'), fullPage: true });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.locator('.model-configuration-form').screenshot({ path: path.join(root, 'docs/evidence/model-configuration-mobile.png') });
  assert.deepEqual(errors, []);
  passed('桌面及390px配置参数、历史与操作按钮可读，页面无横向溢出');
  fs.writeFileSync(path.join(root, '.local/model-configuration-fixture.json'), JSON.stringify({
    schema: 'zhixu_security_test', adminPassword: config['knowledge.bootstrap.password'], userName: editorName, userPassword: password,
    conversation: conversation.id, expectedConversation: await get(editor, `/api/conversations/${conversation.id}`),
    expectedConfiguration: await get(owner, base), expectedHistory: await get(owner, base + '/revisions?size=50'),
    expectedRevision: await get(owner, base + '/revisions/1'),
  }));
  report('model-configuration');
}
run(main, 'model-configuration');
