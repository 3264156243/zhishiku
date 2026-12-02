const { fs, path, root, config, password, assert, get, change, until, setup, upload, openUi, passed, report, run } = require('./governance-e2e-support.cjs');

async function main() {
  const { owner, editor, editorName, library } = await setup('prompts');
  await upload(editor, owner, library, '差旅模板绑定来源');
  const base = '/api/admin/prompt-templates/QA';
  assert.equal((await editor.context.get(base)).status(), 403);
  assert.equal((await editor.context.get(base + '/revisions')).status(), 403);
  assert.equal((await editor.context.get(base + '/revisions/1')).status(), 403);
  assert.equal((await editor.context.put(base, { headers: editor.headers, data: { version: 0, systemPrompt: 'a', businessPrompt: 'b', changeNote: '' } })).status(), 403);
  assert.equal((await owner.context.post(base + '/publish', { data: { version: 0 } })).status(), 403);
  assert.equal((await owner.context.get('/api/admin/prompt-templates/OTHER')).status(), 400);
  passed('普通成员不能读取或修改提示词及历史，发布要求安全令牌，场景标识受校验');

  const c = await (await change(editor, 'post', '/api/conversations', { libraryId: library, title: '成员模板版本记录' })).json();
  let detail = await (await change(editor, 'post', `/api/conversations/${c.id}/turns`, { version: 0, requestId: crypto.randomUUID(), question: '差旅' })).json();
  assert.equal(detail.turns[0].prompt.source, 'BUILTIN');
  const page = await openUi(), errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('button', { name: '提示词模板', exact: true }).click();
  const system = page.getByRole('textbox', { name: '系统提示词', exact: true });
  const business = page.getByRole('textbox', { name: '业务提示词', exact: true });
  const note = page.getByRole('textbox', { name: '版本说明', exact: true });
  async function saveDraft() {
    await page.getByRole('button', { name: '保存提示词草稿', exact: true }).click();
  }
  async function confirm(action) {
    const button = page.getByRole('button', { name: action, exact: true });
    await button.click();
    await button.waitFor({ state: 'hidden' });
  }
  await system.waitFor();
  await page.getByText('尚未发布', { exact: true }).waitFor();
  assert.equal(await system.inputValue(), '');
  assert.ok(await page.getByRole('button', { name: '发布提示词', exact: true }).isDisabled());
  passed('管理入口展示初始未发布状态，已有模拟问答记录内置版本');

  const firstSystem = '内部系统指令甲-privatesentinel';
  const firstBusiness = '模板甲，问题 {{question}}，授权摘录 {{context}}';
  await system.fill(firstSystem); await business.fill(firstBusiness); await note.fill('发布甲版');
  await saveDraft();
  await until(async () => (await get(owner, base)).version === 1, 'draft saved');
  assert.equal((await get(owner, base)).publishedRevision, null);
  await page.getByRole('button', { name: '发布提示词', exact: true }).click();
  await confirm('确认发布提示词');
  await page.getByText('已启用 V1', { exact: true }).waitFor();
  assert.equal((await get(owner, base + '/revisions/1')).systemPrompt, firstSystem);
  detail = await (await change(editor, 'post', `/api/conversations/${c.id}/turns`, { version: 1, requestId: crypto.randomUUID(), question: '差旅' })).json();
  assert.deepEqual(detail.turns.map(t => t.prompt.source), ['BUILTIN', 'PUBLISHED']);
  assert.equal(detail.turns[1].prompt.revision, 1);
  assert.ok(!JSON.stringify(detail).includes('privatesentinel') && !JSON.stringify(detail).includes('fingerprint'));
  passed('页面保存并发布完整系统与业务模板，新问答绑定V1且普通成员响应不含内部模板');

  await system.fill('内部系统指令乙'); await business.fill('模板乙 {{question}} {{context}}'); await note.fill('发布乙版');
  await saveDraft();
  await until(async () => (await get(owner, base)).version === 3, 'second draft');
  detail = await (await change(editor, 'post', `/api/conversations/${c.id}/turns`, { version: 2, requestId: crypto.randomUUID(), question: '差旅' })).json();
  assert.equal(detail.turns[2].prompt.revision, 1);
  await page.getByRole('button', { name: '发布提示词', exact: true }).click();
  await confirm('确认发布提示词');
  await page.getByText('已启用 V2', { exact: true }).waitFor();
  detail = await (await change(editor, 'post', `/api/conversations/${c.id}/turns`, { version: 3, requestId: crypto.randomUUID(), question: '差旅' })).json();
  assert.equal(detail.turns[3].prompt.revision, 2);
  await page.getByRole('button', { name: '查看提示词V1', exact: true }).click();
  await page.locator('.prompt-version-preview').getByText(firstSystem, { exact: true }).waitFor();
  passed('草稿保存后仍使用已发布版本，发布V2只影响后续问答，V1内容可继续查阅');

  await page.getByRole('button', { name: '启用提示词V1', exact: true }).click();
  await confirm('确认启用提示词');
  await page.getByText('已启用 V1', { exact: true }).waitFor();
  assert.equal(await system.inputValue(), '内部系统指令乙');
  detail = await (await change(editor, 'post', `/api/conversations/${c.id}/turns`, { version: 4, requestId: crypto.randomUUID(), question: '差旅' })).json();
  assert.deepEqual(detail.turns.map(t => t.prompt.revision), [1, 1, 1, 2, 1]);
  assert.equal((await owner.context.get(`/api/conversations/${c.id}`)).status(), 404);
  passed('启用历史V1切换后续问答并保留草稿，历史轮次仍保留V2标识，管理员无成员私有会话旁路');

  await system.fill('本窗口未提交的私有指令');
  const remote = await get(owner, base);
  await change(owner, 'put', base, { version: remote.version, systemPrompt: '服务器最新指令', businessPrompt: firstBusiness, changeNote: '远端修改' });
  await page.getByText('服务器已有新版本，当前草稿已保留', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await system.inputValue(), '本窗口未提交的私有指令');
  const saveDraftButton = page.getByRole('button', { name: '保存提示词草稿', exact: true });
  assert.ok(await saveDraftButton.isDisabled());
  await page.getByRole('button', { name: '知识库', exact: true }).click();
  await page.getByRole('button', { name: '继续编辑', exact: true }).waitFor();
  await page.getByRole('button', { name: '继续编辑', exact: true }).click();
  await page.getByRole('button', { name: '加载服务器草稿', exact: true }).click();
  await confirm('确认加载服务器草稿');
  await until(async () => (await system.inputValue()) === '服务器最新指令', 'latest draft loaded');
  passed('多窗口草稿冲突保留未提交文字并禁止覆盖，离开有提示，可显式加载服务器草稿');

  const failure = route => route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"fixture unavailable"}' });
  await page.route('**' + base, failure);
  await page.getByText('提示词读取失败，旧内容已隐藏', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await system.count(), 0);
  assert.equal(await page.locator('.prompt-version-preview').count(), 0);
  await page.unroute('**' + base, failure);
  await page.getByRole('button', { name: '重试提示词', exact: true }).click();
  await system.waitFor();
  passed('模板读取故障隐藏旧草稿和内部版本预览，重试重新授权后恢复');

  const scenario = page.locator('.ant-select').filter({ has: page.getByRole('combobox', { name: '提示词使用场景', exact: true }) });
  await scenario.click(); await page.locator('.ant-select-dropdown:visible').getByText('笔记写作', { exact: true }).click();
  await page.getByText('写作场景已支持模板版本管理，生成流程将在模型联调阶段接入。', { exact: true }).waitFor();
  assert.equal(await system.inputValue(), '');
  await system.fill('写作固定指令'); await business.fill('请改写 {{input}}'); await note.fill('写作版本');
  await saveDraft();
  await until(async () => (await get(owner, '/api/admin/prompt-templates/WRITING')).version === 1, 'writing draft');
  await page.getByRole('button', { name: '发布提示词', exact: true }).click();
  await confirm('确认发布提示词');
  await until(async () => (await get(owner, '/api/admin/prompt-templates/WRITING')).publishedRevision === 1, 'writing published');
  assert.equal((await get(owner, base)).publishedRevision, 1);
  await scenario.click(); await page.locator('.ant-select-dropdown:visible').getByText('知识问答', { exact: true }).click();
  await until(async () => (await system.inputValue()) === '服务器最新指令', 'QA draft restored');
  passed('写作模板独立保存发布，场景切换隔离草稿，问答仍使用自己的启用版本');

  // Create enough published history to exercise the actual cursor controls.
  let state = await get(owner, base);
  for (let number = 3; number <= 12; number++) {
    state = await (await change(owner, 'put', base, { version: state.version, systemPrompt: `系统指令第${number}版`, businessPrompt: firstBusiness, changeNote: `版本${number}` })).json();
    state = await (await change(owner, 'post', base + '/publish', { version: state.version })).json();
  }
  await page.getByRole('button', { name: '查看提示词V12', exact: true }).waitFor({ timeout: 15000 });
  await page.getByRole('button', { name: '更早版本', exact: true }).click();
  await page.getByRole('button', { name: '查看提示词V1', exact: true }).waitFor();
  await page.getByRole('button', { name: '查看提示词V1', exact: true }).click();
  await page.locator('.prompt-version-preview').getByText(firstSystem, { exact: true }).waitFor();
  await page.getByRole('button', { name: '最新版本', exact: true }).click();
  await page.getByRole('button', { name: '查看提示词V12', exact: true }).waitFor();
  passed('已发布版本使用游标分页，最新与更早版本切换后可读不可变的完整历史模板');

  detail = await (await change(editor, 'post', `/api/conversations/${c.id}/turns`, { version: 5, requestId: crypto.randomUUID(), question: '差旅' })).json();
  assert.equal(detail.turns[5].prompt.revision, 12);
  const exportResponse = await editor.context.get(`/api/conversations/${c.id}/export?version=6`);
  assert.equal(exportResponse.status(), 200);
  const markdown = await exportResponse.text();
  assert.ok(markdown.includes('PUBLISHED V12') && !markdown.includes('privatesentinel') && !markdown.includes(firstBusiness));
  const noEvidence = await (await change(editor, 'post', `/api/conversations/${c.id}/turns`, { version: 6, requestId: crypto.randomUUID(), question: '绝无命中的航海主题' })).json();
  assert.equal(noEvidence.turns[6].prompt.source, 'NOT_CALLED');
  passed('导出仅给出提示词版本标识，已发布模板正文保持管理权限，无证据轮次记录未调用模型');

  await until(async () => (await page.locator('.ant-message-notice').count()) === 0, 'messages settled');
  await page.screenshot({ path: path.join(root, 'docs/evidence/prompt-templates-desktop.png'), fullPage: true });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.locator('.prompt-template-form').screenshot({ path: path.join(root, 'docs/evidence/prompt-templates-mobile.png') });
  assert.deepEqual(errors, []);
  passed('桌面及390px模板编辑、版本按钮和历史预览可读，页面无横向溢出');
  fs.writeFileSync(path.join(root, '.local/prompt-templates-fixture.json'), JSON.stringify({
    schema: 'zhixu_security_test', adminPassword: config['knowledge.bootstrap.password'], userName: editorName, userPassword: password,
    conversation: c.id, expectedConversation: await get(editor, `/api/conversations/${c.id}`),
    expectedTemplate: await get(owner, base), expectedHistory: await get(owner, base + '/revisions?size=50'),
    expectedRevision: await get(owner, base + '/revisions/1'), expectedWriting: await get(owner, '/api/admin/prompt-templates/WRITING'),
  }));
  report('prompt-templates');
}
run(main, 'prompt-templates');
