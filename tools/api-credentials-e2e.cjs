const {
  fs,
  path,
  root,
  config,
  password,
  assert,
  get,
  change,
  until,
  setup,
  upload,
  openUi,
  passed,
  report,
  run,
} = require("./governance-e2e-support.cjs");
async function main() {
  const { owner, editor, editorName, editorId, library } = await setup("api");
  const document = await upload(editor, owner, library, "接口差旅资料");
  const foreign = (
    await (
      await change(owner, "post", "/api/libraries", {
        name: "独立隔离B库",
        description: "验证凭据范围",
      })
    ).json()
  ).id;
  const original = await owner.context.post(`/api/libraries/${foreign}/documents`, {
    headers: owner.headers,
    multipart: { file: { name: "恢复校验原件.txt", mimeType: "text/plain",
      buffer: Buffer.from("恢复原件校验。\n".repeat(16000)) } },
  });
  assert.equal(original.status(), 200);
  await change(editor, "post", "/api/notes", { title: "升级保留笔记", content: "笔记正文", version: 0 });
  const conversation = await (await change(editor, "post", "/api/conversations", { libraryId: library, title: "升级保留会话" })).json();
  await change(editor, "post", `/api/conversations/${conversation.id}/turns`, { version: 0, requestId: crypto.randomUUID(), question: "差旅" });
  await change(owner, "put", `/api/admin/model-usage/accounts/${editorId}/quota`, { version: 0, monthlyTokens: 10000, maxConcurrent: 2 });
  const page = await openUi(),
    errors = [];
  page.on("pageerror", (error) => errors.push(error.message));
  await page.getByRole("button", { name: "API 凭据", exact: true }).click();
  await page.getByText("尚未创建 API 凭据", { exact: true }).waitFor();
  await page.getByRole("button", { name: "创建凭据", exact: true }).click();
  await page.getByLabel("凭据名称", { exact: true }).fill("企业集成检索");
  await page.getByRole("button", { name: /^取\s*消$/ }).click();
  await page.getByRole("button", { name: "继续编辑", exact: true }).click();
  assert.equal(
    await page.getByLabel("凭据名称", { exact: true }).inputValue(),
    "企业集成检索",
  );
  await page.getByRole("combobox", { name: "允许访问的知识库", exact: true }).click();
  await page.getByText("提醒策略验证库", { exact: true }).last().click();
  await page.getByLabel("凭据名称", { exact: true }).click();
  for (const label of ["查看知识库", "读取文档", "检索资料"])
    await page.getByLabel(label, { exact: true }).check();
  const created = page.waitForResponse(
    (r) =>
      r.url().endsWith("/api/api-credentials") &&
      r.request().method() === "POST",
  );
  await page
    .getByRole("button", { name: "创建并显示密钥", exact: true })
    .click();
  const issued = await (await created).json();
  assert.ok(
    typeof issued.secret === "string" && issued.secret.startsWith("zk_"),
  );
  const secretField = page.getByLabel("本次生成的完整密钥", { exact: true });
  assert.ok((await secretField.inputValue()) === issued.secret);
  await page
    .getByRole("button", { name: "已保存，关闭窗口", exact: true })
    .click();
  await page.getByRole("button", { name: "已保存并关闭", exact: true }).click();
  await secretField.waitFor({ state: "hidden" });
  await until(
    async () =>
      (await page.locator(".api-credential-records article").count()) === 1,
    "credential listed",
  );
  assert.ok(
    !(await page.locator("body").innerText()).includes(
      issued.secret.substring(36),
    ),
  );
  assert.ok(
    !(
      await page.evaluate(() =>
        JSON.stringify({ ...localStorage, ...sessionStorage }),
      )
    ).includes(issued.secret.substring(36)),
  );
  passed(
    "真实页面创建凭据，取消保留草稿，完整密钥一次展示，关闭后及浏览器存储均无密钥正文",
  );

  const call = (key, endpoint) =>
    owner.context.get(endpoint, {
      headers: { Authorization: "Bearer " + key },
    });
  const route = `/api/open/v1/libraries/${library}/documents/${document}`;
  let response = await call(issued.secret, route);
  assert.equal(response.status(), 200);
  assert.equal((await response.json()).data.title, "接口差旅资料");
  assert.equal(response.headers()["set-cookie"], undefined);
  assert.deepEqual(
    (
      await (await call(issued.secret, "/api/open/v1/libraries")).json()
    ).data.map((x) => x.id),
    [library],
  );
  response = await call(
    issued.secret,
    `/api/open/v1/libraries/${foreign}/documents`,
  );
  assert.equal(response.status(), 404);
  assert.ok(!(await response.text()).includes("独立隔离B库"));
  assert.equal((await owner.context.get(route)).status(), 401);
  passed(
    "真实Bearer请求读取授权资料，范围内库列表正确，跨库返回无元数据404，网页登录态不能代替凭据",
  );

  const fail = (route) =>
    route.fulfill({
      status: 503,
      contentType: "application/json",
      body: '{"message":"fixture unavailable"}',
    });
  await page.route("**/api/api-credentials", fail);
  await page.getByRole("button", { name: "刷新凭据", exact: true }).click();
  await page.getByText("凭据读取失败，旧记录已隐藏", { exact: true }).waitFor();
  assert.equal(await page.locator(".api-credential-records").count(), 0);
  assert.ok(
    await page
      .getByRole("button", { name: "创建凭据", exact: true })
      .isDisabled(),
  );
  await page.unroute("**/api/api-credentials", fail);
  await page.getByRole("button", { name: "重试读取凭据", exact: true }).click();
  await page.getByRole("button", { name: "轮换密钥", exact: true }).waitFor();
  passed("读取故障隐藏旧凭据记录并禁用创建，重试恢复服务器结果");

  await page.getByRole("button", { name: "轮换密钥", exact: true }).click();
  await page.getByLabel("查看知识库", { exact: true }).uncheck();
  await page.getByLabel("读取文档", { exact: true }).uncheck();
  const rotated = page.waitForResponse(
    (r) => r.url().endsWith("/rotate") && r.request().method() === "POST",
  );
  await page
    .getByRole("button", { name: "轮换并显示新密钥", exact: true })
    .click();
  const next = await (await rotated).json();
  await secretField.waitFor();
  assert.ok((await secretField.inputValue()) === next.secret);
  await page
    .getByRole("button", { name: "已保存，关闭窗口", exact: true })
    .click();
  await page.getByRole("button", { name: "已保存并关闭", exact: true }).click();
  await secretField.waitFor({ state: "hidden" });
  assert.equal((await call(issued.secret, route)).status(), 401);
  assert.equal((await call(next.secret, route)).status(), 403);
  response = await call(
    next.secret,
    `/api/open/v1/search?libraryId=${library}&q=${encodeURIComponent("差旅")}`,
  );
  assert.equal(response.status(), 200);
  assert.equal((await response.json()).data.total, 1);
  passed(
    "页面轮换缩小为检索作用域，旧密钥立即失效，新密钥可检索且不能读取文档",
  );

  const memberKey = await (
    await change(editor, "post", "/api/api-credentials", {
      name: "成员服务",
      scopes: ["DOCUMENT_READ"],
      libraryIds: [library],
      expiresAt: new Date(Date.now() + 3600000).toISOString(),
    })
  ).json();
  assert.equal(
    (
      await owner.context.post(
        `/api/api-credentials/${memberKey.credential.id}/revoke`,
        { headers: owner.headers, data: { version: 0 } },
      )
    ).status(),
    404,
  );
  assert.ok(
    !(await get(editor, "/api/api-credentials")).some(
      (x) => x.id === next.credential.id,
    ),
  );
  assert.equal((await call(memberKey.secret, route)).status(), 200);
  assert.equal((await get(owner, "/api/auth/me")).username, "admin");
  await change(
    owner,
    "delete",
    `/api/libraries/${library}/members/${editorId}`,
  );
  assert.equal((await call(memberKey.secret, route)).status(), 404);
  passed("管理员也不能管理其他账号凭据，成员当前权限撤销后原凭据失去资料访问");

  await page.getByRole("button", { name: "撤销凭据", exact: true }).click();
  await page
    .getByRole("button", { name: "撤销凭据", exact: true })
    .last()
    .click();
  await page.getByText("已撤销", { exact: true }).waitFor();
  assert.equal(
    (
      await call(next.secret, `/api/open/v1/search?libraryId=${library}&q=x`)
    ).status(),
    401,
  );
  passed("页面撤销凭据后服务端拒绝原密钥，列表保留撤销记录");

  const active = await (
    await change(owner, "post", "/api/api-credentials", {
      name: "企业检索接入",
      scopes: ["SEARCH"],
      libraryIds: [library],
      expiresAt: new Date(Date.now() + 3600000).toISOString(),
    })
  ).json();
  await page.getByRole("button", { name: "刷新凭据", exact: true }).click();
  await page.getByText("企业检索接入", { exact: true }).waitFor();
  await page.getByText("接口接入说明", { exact: true }).click();
  await until(
    async () => (await page.locator(".ant-message-notice").count()) === 0,
    "notices gone",
  );
  await page.screenshot({
    path: path.join(root, "docs/evidence/api-credentials-desktop.png"),
    fullPage: true,
  });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  );
  await page
    .locator(".api-credentials-page")
    .screenshot({
      path: path.join(root, "docs/evidence/api-credentials-mobile.png"),
    });
  assert.deepEqual(errors, []);
  passed("桌面及390px凭据列表和接口说明无横向溢出，无页面运行异常");

  fs.writeFileSync(
    path.join(root, ".local/api-credentials-fixture.json"),
    JSON.stringify({
      schema: "zhixu_security_test",
      adminPassword: config["knowledge.bootstrap.password"],
      userName: editorName,
      userPassword: password,
      library,
      document,
      activeKey: active.secret,
      revokedKey: next.secret,
      activeId: active.credential.id,
    }),
  );
  report("api-credentials");
}
run(main, "api-credentials");
