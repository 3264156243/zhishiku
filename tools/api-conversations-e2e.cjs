const { randomUUID } = require("node:crypto");
const { fs, path, root, assert, get, change, setup, upload, openUi, passed, report, run } =
  require("./governance-e2e-support.cjs");

async function main() {
  const { owner, editor, library } = await setup("apiask");
  const document = await upload(editor, owner, library, "差旅附件");
  const privateWeb = (await (await change(owner, "post", "/api/conversations", {
    libraryId: library, title: "原有网页会话",
  })).json()).id;

  const page = await openUi();
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  await page.getByText("管理与更多", { exact: true }).click();
  await page.getByRole("button", { name: "API 凭据", exact: true }).click();
  await page.getByRole("button", { name: "创建凭据", exact: true }).click();
  await page.getByLabel("凭据名称", { exact: true }).fill("集成问答");
  await page.getByRole("combobox", { name: "允许访问的知识库", exact: true }).click();
  await page.getByText("提醒策略验证库", { exact: true }).last().click();
  await page.getByLabel("凭据名称", { exact: true }).click();
  await page.getByLabel("知识库问答", { exact: true }).check();
  const creating = page.waitForResponse(r => r.url().endsWith("/api/api-credentials") && r.request().method() === "POST");
  await page.getByRole("button", { name: "创建并显示密钥", exact: true }).click();
  const issued = await (await creating).json();
  assert.deepEqual(issued.credential.scopes, ["KNOWLEDGE_ASK"]);
  await page.getByRole("button", { name: "已保存，关闭窗口", exact: true }).click();
  await page.getByRole("button", { name: "已保存并关闭", exact: true }).click();
  await page.getByText("接口接入说明", { exact: true }).click();
  await page.getByText(/问答创建和提问使用 UUID/).waitFor();
  passed("凭据页面可单独授权知识库问答，并展示接入规则");

  const base = `/api/open/v1/libraries/${library}/conversations`;
  const auth = { Authorization: "Bearer " + issued.secret };
  const createKey = randomUUID();
  const create = () => owner.context.post(base, {
    headers: { ...auth, "Idempotency-Key": createKey }, data: { title: "差旅集成会话" },
  });
  let response = await create();
  assert.equal(response.status(), 200);
  assert.equal(response.headers()["set-cookie"], undefined);
  const conversation = (await response.json()).data;
  assert.equal(conversation.apiManaged, true);
  assert.equal((await (await create()).json()).data.id, conversation.id);
  assert.equal((await owner.context.get(base + "/" + privateWeb, { headers: auth })).status(), 404);
  const other = await (await change(owner, "post", "/api/api-credentials", {
    name: "第二份凭据", scopes: ["KNOWLEDGE_ASK"], libraryIds: [library],
    expiresAt: new Date(Date.now() + 3600000).toISOString(),
  })).json();
  const detail = base + "/" + conversation.id;
  assert.equal((await owner.context.get(detail, { headers: { Authorization: "Bearer " + other.secret } })).status(), 404);
  assert.equal((await owner.context.get(detail)).status(), 401);
  passed("真实 Bearer 请求可重放创建，无 Cookie 写入，其他凭据、网页会话和纯 Cookie 隔离");

  const sendKey = randomUUID();
  const send = () => owner.context.post(detail + "/turns", {
    headers: { ...auth, "Idempotency-Key": sendKey }, data: { question: "差旅", version: 0 },
  });
  const replies = await Promise.all([send(), send()]);
  assert.ok(replies.every(r => r.status() === 200));
  const payloads = await Promise.all(replies.map(r => r.json()));
  assert.deepEqual(...payloads);
  assert.equal(payloads[0].data.turns.length, 1);
  assert.equal(payloads[0].data.turns[0].evidence[0].documentId, document);
  assert.equal(payloads[0].data.conversation.version, 1);
  assert.equal((await get(owner, "/api/auth/me")).username, "admin");
  passed("并发重复提问只产生一轮，引用命中已发布资料，网页账号保持登录");

  await page.getByRole("button", { name: "知识问答", exact: true }).click();
  await page.getByRole("button", { name: /^差旅集成会话/ }).click();
  await page.getByText("API 会话，请使用创建该会话的凭据继续提问。", { exact: true }).waitFor();
  assert.equal(await page.getByRole("button", { name: "发送问题", exact: true }).count(), 0);
  assert.equal(await page.getByRole("button", { name: "重新检索此问题", exact: true }).count(), 0);
  await page.getByText("差旅附件", { exact: true }).waitFor();
  await page.screenshot({ path: path.join(root, "docs/evidence/api-conversations-desktop.png"), fullPage: true, animations: "disabled" });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, "docs/evidence/api-conversations-mobile.png"), fullPage: true, animations: "disabled" });
  passed("网页标识 API 会话，可看已授权引用，桌面和390px视图不展示发送入口");

  await page.getByRole("button", { name: "归档会话", exact: true }).click();
  await page.getByRole("button", { name: "恢复会话", exact: true }).waitFor();
  response = await owner.context.post(detail + "/turns", {
    headers: { ...auth, "Idempotency-Key": randomUUID() }, data: { question: "差旅", version: 2 },
  });
  assert.equal(response.status(), 409);
  const deletion = page.waitForResponse(r => r.url().endsWith("/api/conversations/" + conversation.id) && r.request().method() === "DELETE");
  await page.getByRole("button", { name: "删除会话", exact: true }).click();
  await page.locator(".ant-popover:visible").getByRole("button", { name: /^确\s*[定认]$/ }).click();
  assert.equal((await deletion).status(), 204);
  assert.equal((await create()).status(), 404);
  assert.equal((await owner.context.get(detail, { headers: auth })).status(), 404);
  assert.deepEqual(errors, []);
  passed("账号本人可从网页归档和删除，已归档会话拒绝新问题，已删会话重放不会重新创建");
  const survivingKey = randomUUID();
  response = await owner.context.post(base, {
    headers: { ...auth, "Idempotency-Key": survivingKey }, data: { title: "问答恢复演练" },
  });
  assert.equal(response.status(), 200);
  const survivingId = (await response.json()).data.id;
  const survivingTurn = randomUUID();
  response = await owner.context.post(base + "/" + survivingId + "/turns", {
    headers: { ...auth, "Idempotency-Key": survivingTurn }, data: { question: "差旅", version: 0 },
  });
  assert.equal(response.status(), 200);
  assert.equal((await response.json()).data.turns.length, 1);
  passed("新的 API 会话可以在删除旧会话后独立提交并保存问答");
  fs.writeFileSync(path.join(root, ".local/api-conversations-fixture.json"), JSON.stringify({
    schema: "zhixu_security_test", token: issued.secret, library, document, survivingId,
    survivingKey, survivingTurn, deletedKey: createKey,
  }));
  report("api-conversations", { browser: "Microsoft Edge", mockModel: "mock-v1" });
}

run(main, "api-conversations");
