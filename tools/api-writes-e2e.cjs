const {
  fs, path, root, assert, get, change, until, setup, openUi, passed, report, run,
} = require("./governance-e2e-support.cjs");

async function main() {
  const { owner, editor, editorId, library } = await setup("apiwrite");
  const page = await openUi();
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  await page.getByRole("button", { name: "API 凭据", exact: true }).click();
  await page.getByText("尚未创建 API 凭据", { exact: true }).waitFor();
  await page.getByRole("button", { name: "创建凭据", exact: true }).click();
  await page.getByLabel("凭据名称", { exact: true }).fill("资料写入与审核集成");
  await page.getByRole("combobox", { name: "允许访问的知识库", exact: true }).click();
  await page.getByText("提醒策略验证库", { exact: true }).last().click();
  await page.getByLabel("凭据名称", { exact: true }).click();
  for (const label of ["查看知识库", "读取文档", "检索资料", "上传资料", "提交资料审核", "审核资料"])
    await page.getByLabel(label, { exact: true }).check();
  await page.screenshot({ path: path.join(root, "docs/evidence/api-writes-scopes-desktop.png"), fullPage: true, animations: "disabled" });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, "docs/evidence/api-writes-scopes-mobile.png"), fullPage: true, animations: "disabled" });
  await page.setViewportSize({ width: 1440, height: 1000 });
  const creating = page.waitForResponse(r => r.url().endsWith("/api/api-credentials") && r.request().method() === "POST");
  await page.getByRole("button", { name: "创建并显示密钥", exact: true }).click();
  const reviewer = await (await creating).json();
  assert.equal(reviewer.credential.scopes.length, 6);
  assert.ok((await page.getByLabel("本次生成的完整密钥", { exact: true }).inputValue()) === reviewer.secret);
  await page.getByRole("button", { name: "已保存，关闭窗口", exact: true }).click();
  await page.getByRole("button", { name: "已保存并关闭", exact: true }).click();
  passed("真实凭据页面可选择六种独立操作，桌面与390px表单可用，创建后密钥一次展示");

  async function issue(actor, name, scopes) {
    return (await change(actor, "post", "/api/api-credentials", {
      name, scopes, libraryIds: [library], expiresAt: new Date(Date.now() + 3600000).toISOString(),
    })).json();
  }
  const author = await issue(editor, "资料写入", ["DOCUMENT_UPLOAD", "DOCUMENT_SUBMIT"]);
  const readOnly = await issue(editor, "只读原凭据", ["DOCUMENT_READ"]);
  const base = `/api/open/v1/libraries/${library}/documents`;
  const body = Buffer.from("开放接口制度正文。\n".repeat(18000));
  const upload = (key, idempotency = "e2e-write-upload", bytes = body) => editor.context.post(base, {
    headers: { Authorization: "Bearer " + key, "Idempotency-Key": idempotency },
    multipart: { file: { name: "接口制度.txt", mimeType: "text/plain", buffer: bytes } },
  });
  assert.equal((await upload(readOnly.secret)).status(), 403);
  const escalation = await editor.context.post(`/api/api-credentials/${readOnly.credential.id}/rotate`, {
    headers: editor.headers,
    data: { name: "升级写入", scopes: ["DOCUMENT_READ", "DOCUMENT_UPLOAD"], libraryIds: [library],
      version: 0, expiresAt: new Date(Date.now() + 3600000).toISOString() },
  });
  assert.equal(escalation.status(), 400);
  passed("原只读凭据不能上传，轮换不能扩展为写权限");

  let response = await upload(author.secret);
  assert.equal(response.status(), 200);
  const original = (await response.json()).data;
  assert.equal(original.status, "DRAFT");
  assert.equal(original.parseState, "READY");
  assert.equal(original.replayed, false);
  assert.equal(response.headers()["set-cookie"], undefined);
  const used = (await get(editor, "/api/libraries")).find(x => x.id === library).usedBytes;
  const duplicates = await Promise.all([upload(author.secret), upload(author.secret)]);
  for (const duplicate of duplicates) {
    assert.equal(duplicate.status(), 200);
    assert.deepEqual((await duplicate.json()).data, { ...original, replayed: true });
  }
  assert.equal((await get(editor, "/api/libraries")).find(x => x.id === library).usedBytes, used);
  assert.equal((await get(editor, `/api/libraries/${library}/documents`)).length, 1);
  assert.equal((await upload(author.secret, "e2e-new-key-same-content")).status(), 409);
  assert.equal((await get(editor, "/api/auth/me")).username.startsWith("qa_apiwrite_"), true);
  passed("实际上传存储原件，顺序与并发重试返回同一草稿，同内容改标识返回409，容量只增加一次，网页登录身份保留");

  response = await upload(author.secret, "e2e-write-upload", Buffer.from("被更换的内容"));
  assert.equal(response.status(), 409);
  assert.equal((await response.json()).code, "CONFLICT");
  response = await editor.context.post(base, {
    headers: { Authorization: "Bearer " + author.secret },
    multipart: { file: { name: "缺少请求标识.txt", mimeType: "text/plain", buffer: Buffer.from("内容") } },
  });
  assert.equal(response.status(), 400);
  passed("相同请求标识但内容不同返回409，缺少请求标识返回400");

  const endpoint = `${base}/${original.documentId}/transition`;
  const transition = (key, requestId, version, action) => owner.context.post(endpoint, {
    headers: { Authorization: "Bearer " + key, "Idempotency-Key": requestId }, data: { version, action },
  });
  response = await transition(author.secret, "e2e-write-submit", 0, "submit");
  assert.equal(response.status(), 200);
  assert.equal((await response.json()).data.status, "PENDING");
  assert.equal((await transition(author.secret, "e2e-write-self", 1, "approve")).status(), 403);
  assert.equal((await transition(reviewer.secret, "e2e-write-review", 0, "approve")).status(), 409);
  response = await transition(reviewer.secret, "e2e-write-review", 1, "approve");
  assert.equal(response.status(), 200);
  assert.equal((await response.json()).data.status, "PUBLISHED");
  response = await transition(author.secret, "e2e-write-submit", 0, "submit");
  assert.equal(response.status(), 200);
  assert.deepEqual((await response.json()).data, { ...original, status: "PENDING", version: 1, replayed: true });
  assert.equal((await get(editor, `/api/documents/${original.documentId}`)).status, "PUBLISHED");
  passed("资料提交后由另一账号审核，旧版本冲突后可沿用失败标识重试，已提交标识返回原状态快照");

  await change(owner, "delete", `/api/libraries/${library}/members/${editorId}`);
  assert.equal((await upload(author.secret)).status(), 404);
  assert.equal((await transition(author.secret, "e2e-write-submit", 0, "submit")).status(), 404);
  await change(owner, "put", `/api/libraries/${library}/members`, { userId: editorId, role: "EDITOR", canDownload: true });
  assert.equal((await upload(author.secret)).status(), 200);
  passed("当前成员撤权立即阻止上传和审核历史重放，恢复授权后才可读取原结果");

  await page.getByText("接口接入说明", { exact: true }).click();
  await page.getByText(/相同凭据重试时沿用原标识和完整内容/).waitFor();
  let previousHeight = 0, stableSamples = 0;
  await until(async () => {
    const box = await page.locator(".ant-collapse-content").boundingBox();
    if (!box || box.height < 250) return false;
    stableSamples = Math.abs(box.height - previousHeight) < 0.5 ? stableSamples + 1 : 0;
    previousHeight = box.height;
    return stableSamples >= 3;
  }, "expanded guide geometry stable");
  await until(async () => (await page.locator(".ant-message-notice").count()) === 0, "notices gone");
  await page.screenshot({ path: path.join(root, "docs/evidence/api-writes-desktop.png"), fullPage: true, animations: "disabled" });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.locator(".api-credentials-page").screenshot({ path: path.join(root, "docs/evidence/api-writes-mobile.png"), animations: "disabled" });
  assert.deepEqual(errors, []);
  assert.ok(!(await page.evaluate(() => JSON.stringify({ ...localStorage, ...sessionStorage }))).includes(reviewer.secret.substring(36)));
  passed("接入说明展示上传、审核、版本与重试规则，桌面及移动端无横向溢出，无页面异常");

  await change(editor, "post", "/api/notes", { title: "写API升级保留", content: "原笔记", version: 0 });
  const conversation = await (await change(editor, "post", "/api/conversations", { libraryId: library, title: "升级保留问答" })).json();
  await change(editor, "post", `/api/conversations/${conversation.id}/turns`, {
    version: 0, requestId: crypto.randomUUID(), question: "制度",
  });
  fs.writeFileSync(path.join(root, ".local/api-writes-fixture.json"), JSON.stringify({
    schema: "zhixu_security_test", library, document: original.documentId,
    authorKey: author.secret, reviewKey: reviewer.secret, original,
    uploadKey: "e2e-write-upload", submitKey: "e2e-write-submit", reviewRequestKey: "e2e-write-review",
  }));
  report("api-writes");
}
run(main, "api-writes");
