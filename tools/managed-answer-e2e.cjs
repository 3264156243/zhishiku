const { randomUUID } = require('crypto');
const { fs, path, root, assert, setup, get, change, openUi, passed, report, run } = require('./governance-e2e-support.cjs');

async function main() {
  const settings = Object.fromEntries(fs.readFileSync(path.join(root, '.local/answer-provider.properties'), 'utf8')
    .split(/\r?\n/).filter(line => line.includes('=')).map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)]));
  const secret = settings['knowledge.answer.api-key'];
  const engine = settings['knowledge.answer.model'];
  const approved = settings['knowledge.answer.base-url'];
  const { owner, editor, library } = await setup('managed_answer');
  const other = await (await change(owner, 'post', '/api/libraries', { name: '其他隔离知识库', description: '合成夹具' })).json();
  const route = '/api/admin/answer-provider';
  assert.equal((await editor.context.get(route)).status(), 403);
  assert.equal((await owner.context.put(route, { headers: owner.headers, data: {
    version: 0, baseUrl: 'https://127.0.0.1/v1', model: engine, libraryId: library, apiKey: 'unused-fixture-key'
  } })).status(), 400);
  assert.equal((await get(owner, route)).available, true);
  const page = await openUi();
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
  await page.locator('.nav-secondary>summary').click();
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '检索与模型配置', exact: true }).click();
  await page.getByRole('button', { name: '模型接入', exact: true }).click();
  const drawer = page.getByRole('dialog', { name: '模型接入', exact: true });
  await drawer.getByLabel('模型 ID', { exact: true }).fill(engine);
  const select = drawer.getByRole('combobox', { name: '试用知识库', exact: true });
  await select.focus();
  await select.press('ArrowDown');
  await page.locator('.ant-select-dropdown:visible').getByText('提醒策略验证库', { exact: true }).click();
  try {
    await drawer.getByLabel('API 密钥', { exact: true }).fill(secret);
  } catch {
    throw new Error('Could not populate the private password field');
  }
  await drawer.getByRole('button', { name: '保存接入配置', exact: true }).click();
  await drawer.getByText('密钥已保存', { exact: true }).waitFor();
  assert.equal(await drawer.getByLabel('API 密钥', { exact: true }).inputValue(), '');
  const saved = await get(owner, route);
  assert.equal(saved.baseUrl, approved);
  assert.equal(saved.libraryId, library);
  assert.ok(!JSON.stringify(saved).includes(secret));
  assert.equal((await owner.context.post(`${route}/activation`, { headers: owner.headers,
    data: { version: saved.version, enabled: true } })).status(), 409);
  passed('管理员保存接入配置，普通成员无权限，地址受限，密钥不回显，测试前无法启用');

  await drawer.getByRole('button', { name: '测试连接', exact: true }).click();
  await drawer.locator('.ant-tag').getByText('连接测试通过', { exact: true }).waitFor({ timeout: 40_000 });
  await drawer.getByRole('button', { name: '启用模型', exact: true }).click();
  await page.getByRole('dialog', { name: '启用真实模型？' })
    .getByRole('button', { name: '确认启用', exact: true }).click();
  await drawer.locator('.ant-tag').getByText('已启用', { exact: true }).waitFor();
  assert.deepEqual(await get(owner, `/api/conversations/model?libraryId=${library}`), { engine, simulated: false });
  assert.deepEqual(await get(owner, `/api/conversations/model?libraryId=${other.id}`), { engine: 'mock-v1', simulated: true });
  await page.screenshot({ path: path.join(root, 'docs/evidence/managed-answer-desktop.png'), animations: 'disabled' });
  passed('合成连接测试通过，确认后仅指定库使用真实模型');

  const code = 'GREEN-1849';
  const phrase = 'ConfigFixture';
  const upload = await editor.context.post(`/api/libraries/${library}/documents`, {
    headers: editor.headers, multipart: { file: { name: `${phrase} 合成.txt`, mimeType: 'text/plain',
      buffer: Buffer.from(`${phrase} 是合成测试代号，唯一值为 ${code}。`) } }
  });
  assert.equal(upload.status(), 200);
  const document = (await upload.json()).id;
  await change(editor, 'post', `/api/documents/${document}/transition`, { version: 0, action: 'submit' });
  await change(owner, 'post', `/api/documents/${document}/transition`, { version: 1, action: 'approve' });
  const qa = '/api/admin/prompt-templates/QA';
  const draft = await (await change(owner, 'put', qa, { version: (await get(owner, qa)).version,
    systemPrompt: '只依据当前授予的合成摘录，回答对应代号。',
    businessPrompt: '问题：{{question}}\n资料：{{context}}', changeNote: '后台配置隔离测试' })).json();
  await change(owner, 'post', qa + '/publish', { version: draft.version });
  const conversation = await (await change(owner, 'post', '/api/conversations', { libraryId: library, title: '后台接入合成问答' })).json();
  const answer = await (await change(owner, 'post', `/api/conversations/${conversation.id}/turns`, {
    version: conversation.version, requestId: randomUUID(), question: phrase
  })).json();
  assert.equal(answer.turns[0].engine, engine);
  assert.ok(answer.turns[0].answer.includes(code));
  assert.equal(answer.turns[0].evidence[0].documentId, document);
  await drawer.getByRole('button', { name: '停用模型', exact: true }).click();
  await page.getByRole('dialog', { name: '停用真实模型？' })
    .getByRole('button', { name: '确认停用', exact: true }).click();
  assert.deepEqual(await get(owner, `/api/conversations/model?libraryId=${library}`), { engine: 'mock-v1', simulated: true });
  assert.deepEqual(errors, []);
  passed('启用后真实回答使用合成证据，停用后恢复模拟');
  report('managed-answer', { engine });
}

run(main, 'managed-answer');
