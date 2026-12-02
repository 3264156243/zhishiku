const {
  fs, path, root, config, assert, get, change, until, setup,
  openUi, passed, report, run,
} = require('./governance-e2e-support.cjs');

async function parsedUpload(editor, owner, library, filename) {
  const response = await editor.context.post(`/api/libraries/${library}/documents`, {
    headers: editor.headers,
    multipart: { file: { name: filename, mimeType: 'application/octet-stream',
      buffer: fs.readFileSync(path.join(root, '.local/citation-fixtures', filename)) } },
  });
  assert.equal(response.status(), 200);
  const id = (await response.json()).id;
  await until(async () => (await get(editor, `/api/documents/${id}`)).parseState === 'READY', `parsed ${filename}`);
  let document = await get(editor, `/api/documents/${id}`);
  await change(editor, 'post', `/api/documents/${id}/transition`, { version: document.version, action: 'submit' });
  document = await get(owner, `/api/documents/${id}`);
  await change(owner, 'post', `/api/documents/${id}/transition`, { version: document.version, action: 'approve' });
  return id;
}

async function main() {
  const { owner, editor, editorId, library } = await setup('citation');
  const pdf = await parsedUpload(editor, owner, library, '三页制度.pdf');
  const word = await parsedUpload(editor, owner, library, '差旅办法.docx');
  const excel = await parsedUpload(editor, owner, library, '销售表.xlsx');
  const textBody = '前文😀'.repeat(80) + '海上航行规则🌏<script>window.citationInjected=true</script>' + '后文🌏'.repeat(80);
  const textResponse = await editor.context.post(`/api/libraries/${library}/documents`, {
    headers: editor.headers, multipart: { file: { name: '航行资料.txt', mimeType: 'text/plain', buffer: Buffer.from(textBody) } },
  });
  assert.equal(textResponse.status(), 200);
  const plain = (await textResponse.json()).id;
  await change(editor, 'post', `/api/documents/${plain}/transition`, { version: 0, action: 'submit' });
  await change(owner, 'post', `/api/documents/${plain}/transition`, { version: 1, action: 'approve' });
  const titleResponse = await editor.context.post(`/api/libraries/${library}/documents`, {
    headers: editor.headers, multipart: { file: { name: '仅标题匹配.txt', mimeType: 'text/plain', buffer: Buffer.from('正文只有其他内容') } },
  });
  assert.equal(titleResponse.status(), 200);
  const noLocation = (await titleResponse.json()).id;
  await change(editor, 'post', `/api/documents/${noLocation}/transition`, { version: 0, action: 'submit' });
  await change(owner, 'post', `/api/documents/${noLocation}/transition`, { version: 1, action: 'approve' });
  const conversation = await (await change(owner, 'post', '/api/conversations', { libraryId: library, title: '引用定位验证' })).json();
  let detail;
  const entries = [];
  for (const [question, source] of [['Travel', pdf], ['住宿上限', word], ['高铁', word], ['销售限额', excel], ['海上航行', plain], ['仅标题匹配', noLocation]]) {
    detail = await (await change(owner, 'post', `/api/conversations/${conversation.id}/turns`, {
      version: entries.length, requestId: crypto.randomUUID(), question,
    })).json();
    const turn = detail.turns.at(-1);
    const index = turn.evidence.findIndex(e => e.documentId === source);
    assert.ok(index >= 0);
    const url = `/api/conversations/${conversation.id}/turns/${turn.id}/citations/${index}`;
    const citation = await get(owner, url);
    assert.equal(citation.document.id, source);
    assert.deepEqual(citation.location, turn.evidence[index].location);
    entries.push({ turn, index, url, citation });
  }
  assert.equal(entries[0].citation.location.page, 3);
  assert.equal(entries[0].citation.location.segmentIndex, 2);
  assert.equal(entries[1].citation.location.label, '正文段落2');
  assert.equal(entries[2].citation.location.cell, 'R1C2');
  assert.equal(entries[3].citation.location.sheet, '销售表');
  assert.equal(entries[3].citation.location.cell, 'A2:B2');
  assert.equal(entries[4].citation.location.kind, 'BODY');
  assert.equal(entries[5].citation.location, null);
  passed('真实PDF第3页、Word段落与表格、Excel销售表A2:B2及纯文本引用保存位置和内容版本');

  const page = await openUi(), errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.getByRole('button', { name: '知识问答', exact: true }).click();
  await page.getByRole('button', { name: '引用定位验证', exact: true }).click();
  const turns = page.locator('.conversation-turn');
  const drawer = page.getByRole('dialog', { name: '引用原文', exact: true });
  async function open(index) {
    const entry = entries[index];
    await turns.nth(index).getByRole('button', { name: entry.turn.evidence[entry.index].title, exact: true }).click();
    await drawer.waitFor();
    if (entry.citation.location) {
      await drawer.locator('[data-citation-highlight]').waitFor();
      assert.equal(await drawer.locator('[data-citation-highlight]').textContent(), entry.turn.evidence[entry.index].snippet);
    }
  }
  async function close() {
    await drawer.locator('.ant-drawer-close').click();
    await drawer.waitFor({ state: 'hidden' });
  }
  await open(0);
  await drawer.getByText('已定位到第3页', { exact: true }).waitFor();
  const download = page.waitForResponse(response => response.url().endsWith(`/api/documents/${pdf}/versions/1/download`));
  await drawer.getByRole('button', { name: '查看原件', exact: true }).click();
  assert.equal((await download).status(), 200);
  const frame = drawer.getByTitle('PDF原件预览');
  await frame.waitFor();
  assert.ok((await frame.getAttribute('src')).endsWith('#page=3'));
  await drawer.getByRole('button', { name: '查看提取文字', exact: true }).click();
  await drawer.locator('[data-citation-highlight]').waitFor();
  passed('点击问答引用定位PDF第3页摘录，原件预览使用对应内容版本并携带第3页位置');
  await close();

  await open(1);
  await drawer.getByText('已定位到正文段落2', { exact: true }).waitFor();
  await close();
  const tableButton = turns.nth(2).getByRole('button', { name: '差旅办法', exact: true });
  await tableButton.focus(); await tableButton.press('Enter');
  await drawer.locator('[data-citation-highlight]').waitFor();
  assert.ok((await drawer.locator('[data-citation-highlight]').textContent()).includes('高铁二等座'));
  passed('Word段落和表格引用通过可见按钮与键盘打开，摘录高亮与原位置一致');
  await close();

  await open(3);
  await drawer.getByText('已定位到销售表!A2:B2', { exact: true }).waitFor();
  assert.ok((await drawer.locator('[data-citation-highlight]').textContent()).includes('B2=销售限额500'));
  await page.locator('.ant-drawer-content-wrapper').evaluate(async element => {
    await Promise.all(element.getAnimations({ subtree: true }).map(animation => animation.finished.catch(() => {})));
  });
  await page.screenshot({ path: path.join(root, 'docs/evidence/conversation-citation-desktop.png'), fullPage: true });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await drawer.screenshot({ path: path.join(root, 'docs/evidence/conversation-citation-mobile.png') });
  passed('Excel引用展示销售表及单元格范围，高亮含B2内容，桌面与390px阅读入口无横向溢出');
  await close();

  await open(4);
  assert.equal(await page.evaluate(() => window.citationInjected), undefined);
  assert.ok((await drawer.locator('[data-citation-highlight]').textContent()).includes('<script>'));
  passed('长中文和emoji摘录按原文边界高亮，脚本文字作为文本展示');
  const failure = route => route.fulfill({ status: 503, contentType: 'application/json', body: '{"message":"fixture unavailable"}' });
  await page.route('**' + entries[4].url, failure);
  await drawer.getByText('引用原文暂不可用，内容已隐藏', { exact: true }).waitFor({ timeout: 15000 });
  assert.equal(await drawer.locator('[data-citation-highlight]').count(), 0);
  assert.equal(await drawer.getByRole('heading', { name: '航行资料', exact: true }).count(), 0);
  await page.unroute('**' + entries[4].url, failure);
  await drawer.getByRole('button', { name: '重试引用', exact: true }).click();
  await drawer.locator('[data-citation-highlight]').waitFor();
  passed('引用读取故障后隐藏标题和正文，重试重新鉴权后恢复');
  await close();

  await open(5);
  await drawer.getByText('该引用未采集正文定位，请在原文中核对', { exact: true }).waitFor();
  assert.equal(await drawer.locator('[data-citation-highlight]').count(), 0);
  passed('仅标题命中时显示未采集定位，不生成页码、段落或高亮位置');
  await close();
  assert.equal((await editor.context.get(entries[0].url)).status(), 404);
  const other = await (await change(owner, 'post', '/api/conversations', { libraryId: library, title: '其他引用会话' })).json();
  assert.equal((await owner.context.get(entries[0].url.replace(`/conversations/${conversation.id}/`, `/conversations/${other.id}/`))).status(), 404);
  assert.equal((await owner.context.get(entries[0].url.replace(/\/citations\/\d+$/, '/citations/99'))).status(), 404);
  passed('引用接口拒绝跨账号、跨会话及不存在的引用序号');

  const exportResponse = await owner.context.get(`/api/conversations/${conversation.id}/export?version=${detail.conversation.version}`);
  assert.equal(exportResponse.status(), 200);
  const markdown = await exportResponse.text();
  assert.ok(markdown.includes('第3页') && markdown.includes('销售表\\!A2:B2') && markdown.includes('内容版本：V1'));
  await change(owner, 'put', `/api/conversations/${conversation.id}`, { title: '引用定位验证', state: 'ARCHIVED', version: detail.conversation.version });
  assert.equal((await owner.context.get(entries[0].url)).status(), 200);
  passed('授权Markdown导出保留位置与内容版本，归档会话允许查阅既有引用');

  await open(0);
  const currentPdf = await get(owner, `/api/documents/${pdf}`);
  await change(owner, 'put', `/api/documents/${pdf}/access`, { version: currentPdf.version, restricted: true, userIds: [editorId] });
  await until(async () => (await drawer.count()) === 0 || (await drawer.getByText('引用原文暂不可用，内容已隐藏', { exact: true }).count()) > 0, 'revoked reader cleared');
  assert.equal((await owner.context.get(entries[0].url)).status(), 404);
  const restricted = await get(owner, `/api/conversations/${conversation.id}`);
  assert.equal(restricted.turns[0].evidence[0].location, null);
  passed('已打开引用在来源撤权后清除正文，详情隐藏位置且直接引用地址受限');

  assert.deepEqual(errors, []);
  const current = await get(owner, `/api/conversations/${conversation.id}`);
  fs.writeFileSync(path.join(root, '.local/conversation-citation-fixture.json'), JSON.stringify({
    schema: 'zhixu_security_test', ownerPassword: config['knowledge.bootstrap.password'],
    conversation: conversation.id, expected: current, readableCitationUrl: entries[3].url,
    readableCitation: await get(owner, entries[3].url), hiddenCitationUrl: entries[0].url,
  }));
  report('conversation-citation');
}
run(main, 'conversation-citation');
