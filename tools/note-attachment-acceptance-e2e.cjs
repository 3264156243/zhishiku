// Run with node tools/note-export-acceptance-e2e.cjs <private .local case directory> 050-01|050-03 --with-attachments.
// These checks use the same isolated run as the classification, provenance and Markdown assertions.
const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const { createHash } = require('node:crypto');
const fs = require('node:fs');

const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const action = (scope, name) => scope.getByRole('button', { name, exact: true });
const attachmentPath = note => '/notes/' + note.id + '/attachments';
const exportPath = note => '/notes/' + note.id + '/export';
const readableText = markdown => markdown.replace(/\\([\x21-\x2f\x3a-\x40\x5b-\x60\x7b-\x7e])/gu, '$1');

async function prepareFile({ admin, owner, call }, label) {
  const library = await call(admin, 'post', '/libraries', { name: label + '专用库', description: '' });
  const memberRoute = '/libraries/' + library.id + '/members';
  const membership = { userId: owner.user.id, role: 'READER', canDownload: true };
  await call(admin, 'put', memberRoute, { ...membership, role: 'EDITOR' });
  const name = label + '.txt';
  const bytes = Buffer.from('合成笔记附件：' + label + '\r\n逐字节核对\r\n', 'utf8');
  const uploaded = await owner.http.post('/api/libraries/' + library.id + '/documents', {
    headers: owner.csrf,
    multipart: { file: { name, mimeType: 'text/plain', buffer: bytes } },
  });
  assert.equal(uploaded.status(), 200);
  const { id } = await uploaded.json();
  const route = '/documents/' + id;
  const draft = await call(owner, 'get', route);
  assert.equal(draft.parseState, 'READY');
  // A separate reviewer approves the synthetic original using the normal review flow.
  await call(owner, 'post', route + '/transition', { version: draft.version, action: 'submit' });
  const submitted = await call(admin, 'get', route);
  await call(admin, 'post', route + '/transition', { version: submitted.version, action: 'approve' });
  await call(admin, 'put', memberRoute, membership);
  const document = await call(owner, 'get', route);
  assert.equal(document.status, 'PUBLISHED');
  assert(Number.isInteger(document.contentRevision) && document.contentRevision > 0);
  return { document, route, name, bytes, membership, memberRoute };
}

async function openPanel({ page }, note) {
  await action(page, '管理附件').click();
  const panel = page.getByRole('dialog', { name: '笔记附件', exact: true });
  await panel.waitFor();
  assert.equal(new URL(page.url()).pathname, '/workspace/notes/' + note.id);
  return panel;
}

async function verifyPickerLayout(panel) {
  const search = panel.getByRole('searchbox', { name: '搜索知识库资料', exact: true });
  const gap = await search.evaluate(input => {
    const icon = input.closest('label').querySelector('svg');
    const style = getComputedStyle(input);
    return input.getBoundingClientRect().left
      + parseFloat(style.borderLeftWidth) + parseFloat(style.paddingLeft) - icon.getBoundingClientRect().right;
  });
  assert(gap >= 4, 'Search icon must leave room before the first placeholder/input character');
}

async function closePanel(panel) {
  await panel.getByText('正在处理附件…', { exact: true }).waitFor({ state: 'hidden' });
  await action(panel, '关闭').click();
  await panel.waitFor({ state: 'hidden' });
}

async function attach(ctx, panel, fixture) {
  const { page, note, call, owner, responseFor, track } = ctx;
  const before = await call(owner, 'get', attachmentPath(note));
  await panel.getByRole('searchbox', { name: '搜索知识库资料', exact: true }).fill(fixture.document.title);
  const response = responseFor(page, 'POST', attachmentPath(note));
  await action(panel, '添加附件：' + fixture.document.title).click();
  const receipt = await response;
  track(receipt, 'browser-add-attachment');
  assert.equal(receipt.status(), 200);
  assert.match(receipt.headers()['cache-control'] || '', /no-store/i);
  const state = await receipt.json();
  assert.equal(state.version, before.version + 1);
  const value = state.attachments.find(item => item.documentId === fixture.document.id);
  assert(value, 'Persisted attachment must point to the selected document');
  assert.equal(value.revision, fixture.document.contentRevision);
  assert.equal(value.title, fixture.document.title);
  assert.equal(value.filename, fixture.name);
  assert.equal(value.byteSize, fixture.bytes.length);
  assert.equal(value.available, true);
  assert.equal(value.canDownload, true);
  await action(panel, '下载附件：' + value.title).click({ trial: true });
  const noteAfter = await call(owner, 'get', '/notes/' + note.id);
  assert.equal(noteAfter.version, note.version, 'Attachment changes use their own version');
  return { ...fixture, id: value.id, version: state.version, title: value.title, revision: value.revision };
}

async function download(ctx, button, route, label) {
  const { page, responseFor, track } = ctx;
  const receiptPromise = responseFor(page, 'GET', route);
  const downloadPromise = page.waitForEvent('download');
  downloadPromise.catch(() => {});
  await button.click();
  const receipt = await receiptPromise;
  track(receipt, label);
  assert.equal(receipt.status(), 200);
  assert.match(receipt.headers()['cache-control'] || '', /no-store/i);
  assert.match(receipt.headers()['content-disposition'] || '', /^attachment\b/i);
  const file = await downloadPromise;
  const bytes = fs.readFileSync(await file.path());
  if (receipt.headers()['content-length'])
    assert.equal(bytes.length, Number(receipt.headers()['content-length']));
  return { filename: file.suggestedFilename(), bytes, receipt };
}

function assertMarkdownAttachment(markdown, attachment) {
  const start = markdown.indexOf('## 附件');
  assert(start >= 0, 'Export must visibly explain attachments in a Markdown section');
  const description = readableText(markdown.slice(start));
  assert(description.includes(attachment.title), 'Readable attachment title missing');
  assert(description.includes(attachment.name), 'Readable original filename missing');
  assert.match(description, new RegExp('(?:版本|修订)[^\\d\\n]{0,8}' + attachment.revision + '(?!\\d)'));
}

async function attachAndDownload(ctx) {
  const { note, admin, owner, audit, page, screenshot } = ctx;
  const fixture = await prepareFile(ctx, '验收附件原件');
  const panel = await openPanel(ctx, note);
  const attachment = await attach(ctx, panel, fixture);
  await closePanel(panel);
  const reopened = await openPanel(ctx, note);
  const original = await download(
    ctx, action(reopened, '下载附件：' + attachment.title),
    attachmentPath(note) + '/' + attachment.id + '/file', 'browser-download-attachment',
  );
  assert.equal(original.filename, attachment.name);
  assert.deepEqual(original.bytes, attachment.bytes);
  assert.equal((await audit(admin, owner, 'NOTE_ATTACHMENT_ADDED', 'NOTE_ATTACHMENT', attachment.id)).length, 1);
  assert.equal((await audit(admin, owner, 'NOTE_ATTACHMENT_DOWNLOADED', 'NOTE_ATTACHMENT', attachment.id)).length, 1);
  await verifyPickerLayout(reopened);
  await screenshot(page, 'real-attachment');
  await closePanel(reopened);
  return attachment;
}

function openArchive(buffer) {
  // Independent ZIP reader verifies integrity and hashes without extracting untrusted paths.
  const python = process.env.PYTHON_EXECUTABLE || (process.platform === 'win32' ? 'py' : 'python3');
  const options = !process.env.PYTHON_EXECUTABLE && process.platform === 'win32' ? ['-3'] : [];
  const script = [
    'import hashlib, io, json, sys, zipfile',
    'with zipfile.ZipFile(io.BytesIO(sys.stdin.buffer.read())) as archive:',
    '    assert archive.testzip() is None',
    '    result = []',
    '    for entry in archive.infolist():',
    '        data = archive.read(entry)',
    '        text = data.decode("utf-8") if "/" not in entry.filename and entry.filename.endswith(".md") else None',
    '        result.append(dict(name=entry.filename, sha256=hashlib.sha256(data).hexdigest(), text=text))',
    '    print(json.dumps(result, ensure_ascii=True))',
  ].join('\n');
  const result = spawnSync(python, [...options, '-X', 'utf8', '-c', script], {
    input: buffer, encoding: 'utf8', timeout: 15000, maxBuffer: 2 * 1024 * 1024,
  });
  assert.ifError(result.error);
  assert.equal(result.status, 0, 'ZIP verification failed: ' + result.stderr);
  return JSON.parse(result.stdout);
}

async function exportArchive(ctx, panel, expected, excluded = [], hidden = []) {
  const { note } = ctx;
  const downloaded = await download(ctx, action(panel, '导出附件 ZIP'), exportPath(note), 'browser-export-zip');
  const query = new URL(downloaded.receipt.url()).searchParams;
  assert.equal(query.get('format'), 'zip');
  assert.equal(query.get('version'), String(note.version));
  assert(query.has('attachmentVersion'), 'ZIP download must identify the attachment list the user saw');
  assert.match(downloaded.filename, new RegExp('^笔记-' + note.id + '-.*\\.zip$'));
  assert(!/[<>:"/\\|?*\u0000-\u001f]/u.test(downloaded.filename));
  const entries = openArchive(downloaded.bytes);
  const noteEntry = entries.find(entry => typeof entry.text === 'string');
  assert(noteEntry, 'ZIP must contain a root Markdown document');
  assert(noteEntry.text.includes(note.content));
  const files = entries.filter(entry => entry !== noteEntry);
  assert.equal(files.length, expected.length);
  const links = [...noteEntry.text.matchAll(/\[打开包内文件\]\(<([^>]+)>\)/g)]
    .map(match => decodeURIComponent(match[1]));
  assert.deepEqual(links.sort(), files.map(entry => entry.name).sort(), 'Only packaged originals have ZIP links');
  for (const fixture of expected) {
    const file = files.find(entry => entry.sha256 === digest(fixture.bytes));
    assert(file, 'Packaged attachment bytes must match the original');
    const segments = file.name.split('/');
    assert.equal(segments.length, 2);
    assert.equal(segments[0], 'attachments');
    assert(segments[1] && !/[<>:"\\|?*\u0000-\u001f]/u.test(segments[1]));
    assert(!['..', '.'].includes(segments[1]));
    assertMarkdownAttachment(noteEntry.text, fixture);
  }
  for (const fixture of excluded) {
    assert(!files.some(entry => entry.sha256 === digest(fixture.bytes) || entry.name.includes(fixture.name)));
    assert(!noteEntry.text.includes(fixture.bytes.toString('utf8')), 'Attachment text must not leak into the export');
    if (!hidden.includes(fixture)) assertMarkdownAttachment(noteEntry.text, fixture);
  }
  for (const fixture of hidden) {
    assert(!readableText(noteEntry.text).includes(fixture.title));
    assert(!readableText(noteEntry.text).includes(fixture.name));
  }
  return { filename: downloaded.filename, sha256: digest(downloaded.bytes), files: files.map(({ name, sha256 }) => ({ name, sha256 })) };
}

async function packageAndRevoke(ctx) {
  const { note, admin, owner, page, call, hit, account, audit, screenshot } = ctx;
  const allowedFile = await prepareFile(ctx, '批准附件，原件');
  const restrictedFile = await prepareFile(ctx, '受限附件核验件');
  let panel = await openPanel(ctx, note);
  const allowed = await attach(ctx, panel, allowedFile);
  const restricted = await attach(ctx, panel, restrictedFile);
  const route = attachmentPath(note);
  const archived = exportPath(note) + '?format=zip&version=' + note.version + '&attachmentVersion=' + allowed.version;
  assert.equal((await hit(owner, 'get', archived)).status(), 409, 'Stale attachment snapshot must not export');
  const initial = await exportArchive(ctx, panel, [allowed, restricted]);
  await closePanel(panel);

  const outsider = await account(admin, 'U_B');
  for (const actor of [outsider, admin]) {
    const query = '?format=zip&version=' + note.version + '&attachmentVersion=' + restricted.version;
    const denied = await hit(actor, 'get', exportPath(note) + query);
    const missing = await hit(actor, 'get', exportPath({ id: note.id + 1000000 }) + query);
    assert.equal(denied.status(), 404);
    assert.equal(missing.status(), 404);
    assert(!denied.headers()['content-disposition']);
    const text = await denied.text();
    assert.equal(text, await missing.text());
    for (const privateValue of [note.title, allowed.title, restricted.title])
      assert(!text.includes(privateValue));
    assert.equal((await hit(actor, 'get', route)).status(), 404);
    assert.equal((await hit(actor, 'get', route + '/' + allowed.id + '/file')).status(), 404);
  }

  await call(admin, 'put', restricted.memberRoute, { ...restricted.membership, canDownload: false });
  const readable = await call(owner, 'get', route);
  const noDownload = readable.attachments.find(item => item.id === restricted.id);
  assert.equal(noDownload.available, true);
  assert.equal(noDownload.title, restricted.title);
  assert.equal(noDownload.canDownload, false);
  assert.equal((await hit(owner, 'get', route + '/' + restricted.id + '/file')).status(), 403);
  panel = await openPanel(ctx, note);
  await panel.getByText(restricted.title, { exact: true }).waitFor();
  assert.equal(await action(panel, '下载附件：' + restricted.title).count(), 0);
  const visibleWithoutBytes = await exportArchive(ctx, panel, [allowed], [restricted]);
  await closePanel(panel);

  const document = await call(admin, 'get', restricted.route);
  await call(admin, 'put', restricted.route + '/access', { version: document.version, restricted: true, userIds: [admin.user.id] });
  const masked = (await call(owner, 'get', route)).attachments.find(item => item.id === restricted.id);
  assert.equal(masked.available, false);
  assert.equal(masked.canDownload, false);
  for (const key of ['title', 'filename', 'documentId', 'byteSize', 'revision']) assert(masked[key] == null, key);
  const denied = await hit(owner, 'get', route + '/' + restricted.id + '/file');
  assert.equal(denied.status(), 404);
  assert(!denied.headers()['content-disposition']);
  panel = await openPanel(ctx, note);
  const afterRevoke = await exportArchive(ctx, panel, [allowed], [restricted], [restricted]);
  assert.equal(await panel.getByText(restricted.title, { exact: true }).count(), 0);
  assert.equal(await action(panel, '下载附件：' + restricted.title).count(), 0);
  await verifyPickerLayout(panel);
  await screenshot(page, 'mobile-attachment-revocation');
  await closePanel(panel);
  const audits = await audit(admin, owner, 'NOTE_ARCHIVE_EXPORTED', 'NOTE', note.id);
  assert.equal(audits.length, 3);
  return { initial, visibleWithoutBytes, afterRevoke, auditCount: audits.length,
    maskedTitle: restricted.title, maskedFilename: restricted.name };
}

module.exports = { attachAndDownload, assertMarkdownAttachment, packageAndRevoke, readableText };
