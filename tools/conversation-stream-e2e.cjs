const { assert, password, setup, upload, get, change, openUi, until, passed, report, run, path, root } =
  require('./governance-e2e-support.cjs');
const { spawnSync } = require('child_process');

async function main() {
  const { owner, editor, editorId, editorName, library } = await setup('web_generation');
  await upload(editor, owner, library, '网页身份校验制度');
  const conversation = await (await change(editor, 'post', '/api/conversations', { libraryId: library, title: '网页生成身份回归' })).json();
  const page = await openUi(editorName, password), errors = [];
  page.on('pageerror', error => errors.push(error.message));
  async function openConversation() {
    await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '知识问答', exact: true }).click();
    await page.getByRole('button', { name: '网页生成身份回归', exact: true }).click();
  }
  await openConversation();
  await page.getByLabel('问题或检索关键词', { exact: true }).fill('身份校验');
  const pending = page.waitForRequest(request => request.url().endsWith(`/api/conversations/${conversation.id}/turns/stream`) && request.method() === 'POST');
  const completed = page.waitForResponse(response => response.url().endsWith(`/api/conversations/${conversation.id}/turns/stream`) && response.request().method() === 'POST');
  await page.getByRole('button', { name: '发送问题', exact: true }).click();
  const payload = (await pending).postDataJSON();
  const streamed = await completed; assert.equal(streamed.status(), 200);
  assert.ok(streamed.headers()['content-type'].startsWith('text/event-stream'));
  await page.getByText(/模拟响应：/).waitFor();
  await until(async () => await page.getByLabel('问题或检索关键词', { exact: true }).inputValue() === '', 'SSE completion consumed by UI');
  const detail = await get(editor, `/api/conversations/${conversation.id}`);
  assert.equal(detail.turns.length, 1); assert.equal(detail.turns[0].evidence.length, 1);
  passed('真实网页分阶段问答正常完成，授权引用和会话记录保留');

  await change(editor, 'post', `/api/conversations/${conversation.id}/turns`, payload);
  assert.equal((await get(editor, `/api/conversations/${conversation.id}`)).turns.length, 1);
  passed('同一问题请求重放不追加第二条回答');
  let failedKey;
  await page.route(url => url.pathname === `/api/conversations/${conversation.id}/turns/stream`, async route => {
    failedKey = route.request().postDataJSON().requestId;
    await route.fulfill({ status: 502, contentType: 'application/json', body: JSON.stringify({ message: '合成失败响应，请重试' }) });
  }, { times: 1 });
  await page.getByLabel('问题或检索关键词', { exact: true }).fill('身份校验重试');
  await page.getByRole('button', { name: '发送问题', exact: true }).click();
  await page.getByText('合成失败响应，请重试', { exact: true }).waitFor();
  await until(async () => !(await page.getByRole('button', { name: '发送问题', exact: true }).isDisabled()), 'failed attempt settled');
  const retry = page.waitForRequest(request => request.url().endsWith(`/api/conversations/${conversation.id}/turns/stream`) && request.method() === 'POST');
  const retried = page.waitForResponse(response => response.url().endsWith(`/api/conversations/${conversation.id}/turns/stream`) && response.request().method() === 'POST');
  await page.getByRole('button', { name: '发送问题', exact: true }).click();
  assert.notEqual((await retry).postDataJSON().requestId, failedKey);
  const retryStream = await retried; assert.equal(retryStream.status(), 200);
  await until(async () => await page.getByLabel('问题或检索关键词', { exact: true }).inputValue() === '', 'retry SSE completion consumed by UI');
  assert.equal((await get(editor, `/api/conversations/${conversation.id}`)).turns.length, 2);
  passed('合成502响应后，重新发送使用新的尝试编号并可正常完成');
  await page.route(url => url.pathname === `/api/conversations/${conversation.id}/turns/stream`, async route => {
    await route.fulfill({ status: 200, contentType: 'text/event-stream', body:
      'event: progress\ndata: {"phase":"GENERATING"}\n\n' +
      'event: answer\ndata: {"text":"应隐藏的临时片段","turnId":1}\n\n' +
      'event: error\ndata: {"status":404,"message":"来源权限发生变化"}\n\n' });
  }, { times: 1 });
  await page.getByLabel('问题或检索关键词', { exact: true }).fill('身份变更合成检查');
  await page.getByRole('button', { name: '发送问题', exact: true }).click();
  await page.getByText('来源权限发生变化', { exact: true }).waitFor();
  await until(async () => !(await page.getByRole('button', { name: '发送问题', exact: true }).isDisabled()), 'stream failure settled');
  assert.equal(await page.getByText('应隐藏的临时片段', { exact: true }).count(), 0);
  assert.equal((await get(editor, `/api/conversations/${conversation.id}`)).turns.length, 2);
  passed('合成SSE权限错误后移除临时回答片段，不写入会话缓存');
  await page.evaluate(id => {
    const original = window.fetch, encoder = new TextEncoder();
    window.fetch = async (input, options) => {
      if (String(input).endsWith(`/api/conversations/${id}/turns/stream`)) {
        const body = new ReadableStream({ start(controller) {
          window.__finishSyntheticStream = () => { window.fetch = original; controller.enqueue(encoder.encode('event: error\ndata: {"status":502,"message":"合成流式检查结束"}\n\n')); controller.close(); };
          controller.enqueue(encoder.encode('event: progress\ndata: {"phase":"GENERATING"}\n\n'));
          options?.signal?.addEventListener('abort', () => controller.error(new DOMException('aborted','AbortError')), { once: true });
        } });
        return new Response(body, { headers: { 'Content-Type': 'text/event-stream' } });
      }
      return original(input, options);
    };
  }, conversation.id);
  await page.getByLabel('问题或检索关键词', { exact: true }).fill('流式界面检查');
  await page.getByRole('button', { name: '发送问题', exact: true }).click();
  const live = page.locator('.conversation-live [role="status"]');
  await live.getByText('正在生成回答…', { exact: true }).waitFor();
  assert.equal(await page.getByLabel('问题或检索关键词', { exact: true }).isDisabled(), true);
  await live.scrollIntoViewIfNeeded();
  await page.screenshot({ path: path.join(root, 'docs/evidence/conversation-progress-desktop.png') });
  await page.setViewportSize({ width: 390, height: 844 });
  await live.scrollIntoViewIfNeeded();
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, 'docs/evidence/conversation-progress-mobile.png') });
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.evaluate(() => window.__finishSyntheticStream());
  await page.getByText('合成流式检查结束', { exact: true }).waitFor();
  await until(async () => !(await page.getByRole('button', { name: '发送问题', exact: true }).isDisabled()), 'synthetic live stream settled');
  passed('持续SSE进度可在桌面和390px查看，发送禁用且错误结束后解除等待（合成传输）');
  const generationRoute = `/api/conversations/${conversation.id}/generations`;
  const records = await get(editor, generationRoute);
  assert.equal(records.length, 2);
  assert.ok(records.every(row => row.state === 'SUCCEEDED' && row.turnId));
  const lateStop = await (await change(editor, 'post', generationRoute + '/' + payload.requestId + '/cancel')).json();
  assert.equal(lateStop.state, 'SUCCEEDED');
  assert.equal((await owner.context.get(generationRoute)).status(), 404);
  passed('生成记录保存成功状态和回答关联，完成后的停止保持成功，其他账号无法读取记录');

  const orphan = crypto.randomUUID();
  function fixture(mode) {
    const result = spawnSync('py', ['-3.13', '-X', 'utf8', path.join(root, 'tools/seed-generation-attempt.py'), mode, String(conversation.id), String(editorId), orphan], { encoding: 'utf8', windowsHide: true });
    assert.equal(result.status, 0, 'isolated generation fixture: ' + result.stderr);
  }
  fixture('seed');
  const stop = page.getByRole('button', { name: '停止生成', exact: true });
  await stop.waitFor();
  await stop.click();
  await page.getByText('正在停止', { exact: true }).waitFor();
  assert.equal((await get(editor, generationRoute)).find(row => row.requestKey === orphan).state, 'CANCEL_REQUESTED');
  fixture('expire');
  await until(async () => (await get(editor, generationRoute)).find(row => row.requestKey === orphan).state === 'TIMED_OUT', 'abandoned generation fenced by deadline');
  await page.getByRole('button', { name: '生成记录', exact: true }).click();
  const history = page.getByRole('dialog', { name: '生成记录', exact: true });
  await history.getByText('已超时', { exact: true }).waitFor();
  async function stableHistory(width, height) {
  let stable = 0, previous = '';
  await until(async () => {
    const box = await history.boundingBox();
    if (!box || box.x < -1 || box.x + box.width > width + 1 || box.y < -1 || box.y + box.height > height + 1) { stable = 0; return false; }
    const current = JSON.stringify([box.x, box.width].map(value => Math.round(value * 100) / 100));
    stable = previous === current ? stable + 1 : 1; previous = current; return stable >= 3;
  }, 'generation history drawer stable');
  }
  await stableHistory(1440,1000);
  await page.screenshot({ path: path.join(root, 'docs/evidence/conversation-stream-desktop.png') });
  await page.setViewportSize({ width: 390, height: 844 });
  await stableHistory(390,844);
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, 'docs/evidence/conversation-stream-mobile.png') });
  await page.setViewportSize({ width: 1440, height: 1000 });
  await history.locator('.ant-drawer-close').click();
  passed('遗留生成夹具可从页面请求停止，超过处理期限后标为超时并解除占用，移动宽度下记录可查看');
  await page.reload(); await openConversation();
  await page.getByText(/模拟响应：/).first().waitFor();
  assert.equal((await get(editor, '/api/auth/me')).id, editorId);
  passed('刷新页面后身份不变，重新读取本人历史');

  await change(owner, 'post', `/api/admin/users/${editorId}/logout`);
  await page.getByLabel('账号', { exact: true }).waitFor();
  assert.equal(await page.getByText(/模拟响应：/).count(), 0);
  assert.equal((await editor.context.get('/api/auth/me')).status(), 401);
  passed('强制下线后两个独立会话失效，页面隐藏历史并要求重新登录');

  await page.getByLabel('账号', { exact: true }).fill(editorName);
  await page.getByLabel('密码', { exact: true }).fill(password);
  await page.getByRole('button', { name: /^登\s*录$/ }).click();
  await openConversation(); await page.getByText(/模拟响应：/).first().waitFor();
  await page.getByRole('button', { name: '账号菜单', exact: true }).click();
  await page.getByRole('menuitem', { name: /退出登录/ }).click();
  await page.getByLabel('账号', { exact: true }).waitFor();
  assert.equal(await page.getByText(/模拟响应：/).count(), 0);
  passed('重新登录可读原历史，正常退出后页面不保留受保护会话内容');

  await change(owner, 'post', '/api/admin/users', { username: 'qa_web_generation_peer', displayName: '另一位成员', password });
  const peerId = (await get(owner, '/api/admin/users')).find(user => user.username === 'qa_web_generation_peer').id;
  async function loginUi(name) {
    await page.getByLabel('账号', { exact: true }).fill(name);
    await page.getByLabel('密码', { exact: true }).fill(password);
    await page.getByRole('button', { name: /^登\s*录$/ }).click();
    await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
  }
  await loginUi(editorName);
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  let arrived;
  const held = new Promise(resolve => { arrived = resolve; });
  await page.route(url => url.pathname === `/api/conversations/${conversation.id}` && url.searchParams.has('epochProbe'), async route => {
    const response = await route.fetch(); assert.equal(response.status(), 200);
    arrived(); await gate; await route.fulfill({ response });
  }, { times: 1 });
  await page.evaluate(async id => {
    const client = await import('/src/api.ts');
    window.__epochOutcome = 'waiting';
    void client.api(`/conversations/${id}?epochProbe=1`).then(() => { window.__epochOutcome = 'applied'; }, error => { window.__epochOutcome = error.name; });
  }, conversation.id);
  await held;
  await page.getByRole('button', { name: '账号菜单', exact: true }).click();
  await page.getByRole('menuitem', { name: /退出登录/ }).click();
  await page.getByLabel('账号', { exact: true }).waitFor();
  await loginUi('qa_web_generation_peer');
  release();
  await until(async () => await page.evaluate(() => window.__epochOutcome) === 'AbortError', 'old response discarded across account change');
  const currentUser = await (await page.request.get('http://127.0.0.1:5174/api/auth/me')).json();
  assert.equal(currentUser.id, peerId);
  assert.equal(await page.getByLabel('账号', { exact: true }).count(), 0);
  assert.equal(await page.getByText(/模拟响应：/).count(), 0);
  passed('退出并切换账号后，旧身份已授权但被网络延迟的200响应以AbortError废弃，不影响新账号身份');
  const parserChecks = await page.evaluate(async () => {
    const client = await import('/src/api.ts'), originalFetch = window.fetch;
    await client.refreshCsrf();
    const nonce = crypto.randomUUID(), encoder = new TextEncoder();
    const complete = 'event: progress\ndata: {"phase":"GENERATING"}\n\n' +
      'event: answer\ndata: {"text":"跨字节中文😀","turnId":1}\n\n' +
      'event: done\ndata: '+JSON.stringify({requestId:nonce,turnId:1,conversationId:1})+'\n\n';
    const outcomes=[];
    try {
      const bytes=encoder.encode(complete);
      window.fetch=async ()=>new Response(new ReadableStream({start(controller){ for(const byte of bytes) controller.enqueue(Uint8Array.of(byte));controller.close();}}),{headers:{'Content-Type':'text/event-stream'}});
      const events=[];
      await client.streamGeneration('/synthetic-parser', {requestId:nonce}, event=>events.push(event), new AbortController());
      outcomes.push(events.find(event=>event.kind==='answer')?.text==='跨字节中文😀');
      window.fetch=async ()=>new Response(complete.split('event: done')[0],{headers:{'Content-Type':'text/event-stream'}});
      try {await client.streamGeneration('/synthetic-parser', {requestId:nonce}, ()=>{}, new AbortController());outcomes.push(false);} catch(error){outcomes.push(error.message.includes('连接已断开'));}
      window.fetch=async ()=>new Response(complete.replace(nonce,crypto.randomUUID()),{headers:{'Content-Type':'text/event-stream'}});
      try {await client.streamGeneration('/synthetic-parser', {requestId:nonce}, ()=>{}, new AbortController());outcomes.push(false);} catch(error){outcomes.push(error.message.includes('完成事件不匹配'));}
    } finally {window.fetch=originalFetch;}
    return outcomes;
  });
  assert.deepEqual(parserChecks,[true,true,true]);
  passed('前端SSE解析处理单字节UTF8分片，拒绝截断连接和不匹配的完成编号（合成传输）');
  assert.deepEqual(errors, []);
  report('conversation-stream', { browser: 'Microsoft Edge', database: 'MySQL 8', model: 'mock-v1', scope: 'real local SSE with mock model; inherited generation history and identity regression; SQL abandoned attempt, 502/404 and delayed 200 intercepted; client UTF8 and truncation checks use synthetic ReadableStream; no external provider call' });
}

run(main, 'conversation-stream');
