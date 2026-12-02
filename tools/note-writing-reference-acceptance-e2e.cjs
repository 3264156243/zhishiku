// Run the shared isolated harness with a TC-047 case and --with-references.
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');

const approvedLibrary = 1;
const excludedTail = '整篇源资料尾部不允许发送';

async function publish(ctx, label) {
  const { admin, owner, call } = ctx;
  const library = await call(admin, 'post', '/libraries', { name: label + '库', description: '' });
  const memberRoute = '/libraries/' + library.id + '/members';
  const membership = { userId: owner.user.id, role: 'EDITOR', canDownload: false };
  await call(admin, 'put', memberRoute, membership);
  const text = '参考摘要边界：' + label + '😀\r\n' + '甲'.repeat(1800) + '\r\n' + excludedTail;
  const created = await owner.http.post('/api/libraries/' + library.id + '/documents', {
    headers: owner.csrf,
    multipart: {
      file: { name: label + '.txt', mimeType: 'text/plain', buffer: Buffer.from(text, 'utf8') },
    },
  });
  assert.equal(created.status(), 200, 'Upload a real synthetic original');
  const { id } = await created.json();
  const route = '/documents/' + id;
  const draft = await call(owner, 'get', route);
  assert.equal(draft.parseState, 'READY');
  await call(owner, 'post', route + '/transition', { version: draft.version, action: 'submit' });
  const reviewed = await call(admin, 'get', route);
  await call(admin, 'post', route + '/transition', { version: reviewed.version, action: 'approve' });
  const doc = await call(owner, 'get', route);
  assert.equal(doc.status, 'PUBLISHED');
  assert.equal(doc.parseState, 'READY');
  assert(Number.isSafeInteger(doc.version));
  return { libraryId: library.id, doc, route, memberRoute, membership, sourceText: text };
}

const identifier = source => ({ documentId: source.doc.id, version: source.doc.version });
const referenceRoute = (ctx, note, source) =>
  ctx.writing(note.id, 'references') + '?' + new URLSearchParams(identifier(source));

async function readReference(ctx, note, source) {
  const response = await ctx.hit(ctx.owner, 'get', referenceRoute(ctx, note, source));
  assert.equal(response.status(), 200);
  ctx.assertNoStore(response);
  const ref = await response.json();
  assert.deepEqual(Object.keys(ref).sort(), ['documentId', 'excerpt', 'title', 'version']);
  assert.deepEqual({ documentId: ref.documentId, version: ref.version }, identifier(source));
  assert.equal(ref.title, source.doc.title);
  const size = [...ref.excerpt].length;
  assert(size > 0 && size <= 800, 'Source excerpt must stay within 800 code points');
  assert(ref.excerpt.startsWith(source.sourceText.split('\r\n')[0]));
  assert(!ref.excerpt.includes(excludedTail), 'Full source must not be returned');
  return ref;
}

function activate(ctx, note, operation, sourceList, requestId = randomUUID()) {
  return {
    ...ctx.selectionRequest(note, ctx.selection, operation),
    requestId,
    ...(sourceList.length ? { references: sourceList.map(identifier) } : {}),
  };
}

async function addReference(ctx, dialog, source, excerpt) {
  await dialog.getByRole('searchbox', { name: '搜索参考资料', exact: true }).fill(source.doc.title);
  await ctx.button(dialog, '添加参考资料：' + source.doc.title).click();
  const selected = dialog.getByRole('region', { name: '参考资料预览', exact: true });
  await selected.getByText(excerpt, { exact: true }).waitFor();
  return selected;
}

async function storedSources(ctx, note) {
  const stored = await ctx.call(ctx.admin, 'get', '/admin/round146/sources/' + note.id);
  return stored.map(row => Object.fromEntries(Object.entries(row).map(([key, value]) => [key.toLowerCase(), value])));
}

async function assertHidden(ctx, actor, method, route, payload, sensitive) {
  const rejected = await ctx.hit(actor, method, route, payload);
  assert.equal(rejected.status(), 404, method + ' ' + route);
  const response = await rejected.text();
  for (const text of sensitive) assert(!response.includes(text), 'Protected text leaked after revoke');
}

async function grant(ctx, source) {
  await ctx.call(ctx.admin, 'put', source.memberRoute, source.membership);
}

async function revoke(ctx, source) {
  const response = await ctx.hit(ctx.admin, 'delete', source.memberRoute + '/' + ctx.owner.user.id);
  assert([200, 204].includes(response.status()), 'Revoke source library membership');
}

async function normal(ctx) {
  const { admin, owner, call, hit, digest, record, fingerprint, proposed, prefix, suffix, selection } = ctx;
  const source = await publish(ctx, '写作授权资料甲');
  assert.equal(source.libraryId, approvedLibrary);
  const note = await ctx.createNote(owner);
  const noteRoute = ctx.notePath(note.id);
  const availability = await call(owner, 'get', ctx.writing(note.id, 'availability'));
  assert.equal(availability.available, true);
  assert.equal(availability.referencesAllowed, true);
  const ref = await readReference(ctx, note, source);
  const before = await fingerprint(admin, note);

  const page = await ctx.openEditor(owner, note, 1440);
  const dialog = await ctx.openWriting(page, note, selection, 'SUMMARIZE');
  await addReference(ctx, dialog, source, ref.excerpt);
  if (ctx.submission) await ctx.submission.verifyModelStatus(ctx, 'empty');
  const plan = ctx.expectModel('SUMMARIZE', selection, {
    references: [ref.excerpt], result: proposed, mode: ctx.submission ? 'hold' : 'success',
  });
  const pending = ctx.generate(page, dialog, note);
  pending.catch(() => {});
  try {
    await ctx.waitSeen(plan);
    if (ctx.submission) await ctx.submission.verifyModelStatus(ctx, 'running');
  } finally {
    plan.release.resolve();
  }
  const reply = await pending;
  assert.equal(reply.status(), 200);
  ctx.assertNoStore(reply);
  const command = reply.request().postDataJSON();
  assert.deepEqual(command, activate(ctx, note, 'SUMMARIZE', [source], command.requestId));
  const candidate = await reply.json();
  assert.equal(candidate.result, proposed);
  await dialog.getByText(proposed, { exact: true }).waitFor();
  assert.deepEqual(await fingerprint(admin, note), before);
  assert.deepEqual(await storedSources(ctx, note), []);
  await ctx.screenshot(page, 'authorized-reference-preview');
  record('员工在实际知识库检索中选中获批资料，浏览器和模型只接收800字以内的限定摘录，预览不写入笔记');

  const applyReply = ctx.browserResponse(page, note.id, 'apply');
  await ctx.button(dialog, '确认替换').click();
  const applied = await applyReply;
  assert.equal(applied.status(), 200);
  ctx.assertNoStore(applied);
  const receipt = await applied.json();
  await dialog.waitFor({ state: 'hidden' });
  const saved = await call(owner, 'get', noteRoute);
  assert.equal(saved.version, note.version + 1);
  assert.equal(saved.title, note.title);
  assert.equal(saved.content, prefix + proposed + suffix);
  assert.equal(saved.writingBound, true);
  const dependencies = await storedSources(ctx, saved);
  assert.deepEqual(dependencies, [{
    library_id: approvedLibrary, document_id: ref.documentId, document_version: ref.version,
  }]);
  assert.deepEqual(await call(owner, 'post', ctx.writing(note.id, 'apply'), { candidateId: candidate.candidateId }), receipt);
  const after = await fingerprint(admin, saved);
  assert.deepEqual(after.history, [...before.history, after.saved]);
  const markdown = await hit(owner, 'get', noteRoute + '/export?format=md&version=' + saved.version);
  assert.equal(markdown.status(), 200);
  assert((await markdown.text()).includes(proposed));
  let publication;
  if (ctx.submission) {
    record('确认仅替换选区且固定资料版本，版本历史与重复回执一致');
    publication = await ctx.submission.verifyPublishedSubmission(ctx, page, saved, source);
  } else {
    assert.deepEqual(await call(owner, 'get', noteRoute + '/submission-targets?version=' + saved.version), []);
    assert.equal((await hit(owner, 'post', noteRoute + '/submissions', {
      version: saved.version, libraryId: source.libraryId,
    })).status(), 409);
    record('确认后仅替换选区并固定来源文档版本，版本历史和重复回执一致；带写作来源的笔记禁止提交入库');
  }

  await revoke(ctx, source);
  const restricted = await call(owner, 'get', noteRoute);
  assert.equal(restricted.restricted, true);
  assert.equal(restricted.title, '来源受限笔记');
  assert.equal(restricted.content, '');
  const all = await call(owner, 'get', '/notes');
  const listed = all.find(row => row.id === note.id);
  if (listed) assert.deepEqual(listed, restricted, 'An unfiltered row must match the redacted note');
  const matches = await call(owner, 'get', '/notes/search?q=' + encodeURIComponent(saved.title));
  assert(!matches.some(row => row.id === note.id));
  for (const [method, route, payload] of [
    ['get', noteRoute + '/history'],
    ['get', noteRoute + '/history/' + note.version],
    ['get', noteRoute + '/history/' + saved.version],
    ['get', noteRoute + '/export?format=md&version=' + saved.version],
    ['get', noteRoute + '/attachments'],
    ['get', noteRoute + '/submission-targets?version=' + saved.version],
    ['post', noteRoute + '/restore', { currentVersion: saved.version, targetVersion: note.version }],
    ['post', noteRoute + '/submissions', { version: saved.version, libraryId: source.libraryId }],
    ['post', ctx.writing(note.id, 'apply'), { candidateId: candidate.candidateId }],
  ]) {
    await assertHidden(ctx, owner, method, route, payload, [note.title, proposed, ref.excerpt]);
  }
  assert.deepEqual(await fingerprint(admin, saved), after);
  await grant(ctx, source);
  assert.equal((await call(owner, 'get', noteRoute)).content, saved.content);
  assert.deepEqual(await storedSources(ctx, saved), dependencies);
  assert.equal(ctx.modelCalls.length, 1);
  record('已保存笔记随来源撤权隐藏标题和内容，阻止搜索、历史、恢复、导出、附件与提交，重新授权后恢复读取');
  const deployment = ctx.submission && await ctx.submission.verifyAdminModelPage(ctx);
  if (publication) await ctx.submission.verifyPinnedSource(ctx, source, publication);
  return { selectedExcerptSha256: digest(ref.excerpt), dependencies, saved: after,
    ...(publication ? { submission: publication.receipt, deployment } : {}) };
}

async function failures(ctx) {
  const { owner, admin, call, hit, record, fingerprint, selection } = ctx;
  const source = await publish(ctx, '写作安全获批资料');
  const unapproved = await publish(ctx, '普通可读未获批资料');
  assert.equal(source.libraryId, approvedLibrary);
  assert.notEqual(unapproved.libraryId, approvedLibrary);
  const note = await ctx.createNote(owner);
  const peer = await ctx.account(admin, 'round145_peer');
  const request = activate(ctx, note, 'EXPAND', [source]);
  const generateRoute = ctx.writing(note.id, 'generate');
  const before = await fingerprint(admin, note);
  const ref = await readReference(ctx, note, source);
  assert.equal((await call(owner, 'get', unapproved.route)).id, unapproved.doc.id, 'Second library is readable');
  for (const actor of [peer, admin]) {
    await assertHidden(ctx, actor, 'get', referenceRoute(ctx, note, source), undefined, [note.title, ref.excerpt]);
    await assertHidden(ctx, actor, 'post', generateRoute, request, [note.title, ref.excerpt]);
  }
  for (const denied of [
    await hit(owner, 'get', referenceRoute(ctx, note, unapproved)),
    await hit(owner, 'post', generateRoute, activate(ctx, note, 'EXPAND', [unapproved])),
  ]) {
    assert([403, 404].includes(denied.status()));
    const rejected = await denied.text();
    assert(!rejected.includes(unapproved.doc.title) && !rejected.includes(unapproved.sourceText.slice(0, 20)));
  }
  for (const command of [
    { ...request, references: [identifier(source), identifier(source)] },
    { ...request, references: Array.from({ length: 4 }, (_, index) => ({
      documentId: source.doc.id + index, version: source.doc.version,
    })) },
    { ...request, references: [{ ...identifier(source), excerpt: '不可由浏览器自选外发片段' }] },
  ]) {
    assert.equal((await hit(owner, 'post', generateRoute, command)).status(), 400);
  }
  assert.deepEqual(await ctx.ledger(admin, note), []);
  assert.equal(ctx.modelCalls.length, 0);
  record('非笔记所有者、业务可读但未获批的库、重复或超量引用及伪造摘录在模型调用前被拒绝');

  const plan = ctx.expectModel('EXPAND', selection, { mode: 'failure', references: [ref.excerpt] });
  const failed = await hit(owner, 'post', generateRoute, request);
  await ctx.waitSeen(plan);
  assert.equal(failed.status(), 502);
  const safeError = await failed.text();
  assert(!safeError.includes('private-response-boundary-marker') && !safeError.includes(ref.excerpt));
  assert.deepEqual(await fingerprint(admin, note), before);
  assert.deepEqual(await storedSources(ctx, note), []);
  const old = await hit(owner, 'post', generateRoute, request);
  assert.equal(old.status(), 409);
  assert.equal(ctx.modelCalls.length, 1);
  record('含参考资料的模型故障以安全错误返回，原笔记与来源绑定保持，重试同一请求不会再次调用');

  const previous = ctx.expectModel('REPHRASE', selection);
  const original = await call(owner, 'post', generateRoute, activate(ctx, note, 'REPHRASE', []));
  await ctx.waitSeen(previous);
  await call(owner, 'post', ctx.writing(note.id, 'apply'), { candidateId: original.candidateId });
  assert.deepEqual(await storedSources(ctx, note), []);
  const restored = await call(owner, 'get', ctx.notePath(note.id));
  assert.equal(restored.content, ctx.prefix + ctx.proposed + ctx.suffix);
  assert(!restored.writingBound);
  assert.equal(ctx.modelCalls.length, 2);
  const replaced = ctx.selectionRequest(restored, ctx.proposed, 'REPHRASE');
  const limited = await hit(owner, 'post', generateRoute, {
    ...replaced, requestId: randomUUID(), references: [identifier(source)],
  });
  assert.equal(limited.status(), 429);
  assert.equal(ctx.modelCalls.length, 2);
  record('V91 保留旧客户端无参考资料写作，仍复用调用额度和确认回执');
  return { unchangedAfterProviderFailure: before, ledger: await ctx.ledger(admin, note) };
}

async function conflicts(ctx) {
  const { admin, owner, call, hit, fingerprint, selection, proposed, record } = ctx;
  const source = await publish(ctx, '写作撤权验收资料');
  assert.equal(source.libraryId, approvedLibrary);
  const note = await ctx.createNote(owner);
  const ref = await readReference(ctx, note, source);
  const before = await fingerprint(admin, note);
  const generateRoute = ctx.writing(note.id, 'generate');
  const applyRoute = ctx.writing(note.id, 'apply');
  const hold = ctx.expectModel('REPHRASE', selection, { references: [ref.excerpt], mode: 'hold' });
  const pending = hit(owner, 'post', generateRoute, activate(ctx, note, 'REPHRASE', [source]));
  pending.catch(() => {});
  await ctx.waitSeen(hold);
  await revoke(ctx, source);
  hold.release.resolve();
  const stale = await pending;
  assert([404, 409].includes(stale.status()), 'Do not return the model result after source permissions changed');
  const staleBody = await stale.text();
  assert(!staleBody.includes('candidateId') && !staleBody.includes(proposed) && !staleBody.includes(ref.excerpt));
  assert.deepEqual(await fingerprint(admin, note), before);
  assert.deepEqual(await storedSources(ctx, note), []);
  record('生成期间撤销来源访问后丢弃建议，原笔记和历史无变更');

  await grant(ctx, source);
  const page = await ctx.openEditor(owner, note, 390);
  const dialog = await ctx.openWriting(page, note, selection, 'REPHRASE');
  const selected = await addReference(ctx, dialog, source, ref.excerpt);
  const next = ctx.expectModel('REPHRASE', selection, { references: [ref.excerpt] });
  const generated = await ctx.generate(page, dialog, note);
  await ctx.waitSeen(next);
  assert.equal(generated.status(), 200);
  const candidate = await generated.json();
  await dialog.getByText(proposed, { exact: true }).waitFor();
  await revoke(ctx, source);
  const result = await hit(owner, 'post', applyRoute, { candidateId: candidate.candidateId });
  assert([404, 409].includes(result.status()), 'Server must revalidate sources when applying the candidate');
  const rejected = await result.text();
  assert(!rejected.includes(proposed) && !rejected.includes(ref.excerpt));
  await dialog.getByText(proposed, { exact: true }).waitFor({ state: 'hidden' });
  await selected.getByText(ref.excerpt, { exact: true }).waitFor({ state: 'hidden' });
  assert.equal(await ctx.button(dialog, '确认替换').count(), 0);
  const preview = await dialog.innerText();
  assert(!preview.includes(ref.title), 'Revoked source title should disappear from the dialog');
  assert.equal(await ctx.body(page).inputValue(), ctx.normalized(note.content));
  await ctx.screenshot(page, 'revoked-reference-preview');
  assert.deepEqual(await fingerprint(admin, note), before);
  assert.deepEqual(await storedSources(ctx, note), []);
  assert.equal((await call(owner, 'get', ctx.notePath(note.id))).content, note.content);
  record('预览后撤权阻止确认保存，移动端清除参考资料和建议，既有文本与历史保留');

  await grant(ctx, source);
  const changed = await hit(admin, 'put', source.route + '/metadata', {
    title: '更新后的写作撤权验收资料', version: source.doc.version, source: '', attribution: '',
  });
  assert.equal(changed.status(), 200);
  await assertHidden(ctx, owner, 'get', referenceRoute(ctx, note, source), undefined, [ref.excerpt]);
  await assertHidden(ctx, owner, 'post', generateRoute, activate(ctx, note, 'REPHRASE', [source]), [ref.excerpt]);
  const currentDoc = await call(owner, 'get', source.route);
  assert.equal(currentDoc.version, source.doc.version + 1);
  const currentSource = { ...source, doc: currentDoc };
  await readReference(ctx, note, currentSource);
  const invalid = await hit(admin, 'put', source.route + '/validity', {
    version: currentDoc.version, expiresAt: new Date(Date.now() - 60_000).toISOString(),
  });
  assert.equal(invalid.status(), 200);
  const expired = { ...currentSource, doc: { ...currentDoc, version: currentDoc.version + 1 } };
  await assertHidden(ctx, owner, 'get', referenceRoute(ctx, note, expired), undefined, [ref.excerpt]);
  await assertHidden(ctx, owner, 'post', generateRoute, activate(ctx, note, 'REPHRASE', [expired]), [ref.excerpt]);
  assert.equal(ctx.modelCalls.length, 2);
  record('资料版本变化或到期后拒绝引用，错误响应不泄漏内容且没有追加模型调用');
  return { unchanged: before, ledger: await ctx.ledger(admin, note) };
}

async function verifyReferences(selected, context) {
  if (selected === '047-01') return normal(context);
  if (selected === '047-02') return failures(context);
  return conflicts(context);
}

module.exports = { verifyReferences };
