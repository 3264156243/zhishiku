const { path, root, assert, setup, openUi, upload, get, change, password, passed, report, run } =
  require("./governance-e2e-support.cjs");

async function loginUi(page, username) {
  await page.getByLabel("账号", { exact: true }).fill(username);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: /^登\s*录$/ }).click();
}

async function main() {
  const { owner, editor, editorName, library } = await setup("document_share");
  const title = "受控分享验证资料";
  const document = await upload(editor, owner, library, title);
  const libraryName = (await get(owner, "/api/libraries")).find((item) => item.id === library).name;
  const shares = "/api/documents/" + document + "/shares";
  const recipient = "qa_share_recipient";
  await change(owner, "post", "/api/admin/users", { username: recipient, displayName: "分享接收人", password });
  const recipientId = (await get(owner, "/api/admin/users")).find((item) => item.username === recipient).id;

  const sender = await openUi();
  await sender.getByRole("button", { name: "知识库", exact: true }).click();
  await sender.getByRole("button", { name: new RegExp(libraryName) }).click();
  await sender.getByRole("button", { name: title, exact: true }).click();
  await sender.getByRole("button", { name: "更多操作", exact: true }).click();
  await sender.getByRole("button", { name: "受控分享", exact: true }).click();
  const dialog = sender.getByRole("dialog", { name: "资料分享链接" });
  await dialog.getByRole("textbox", { name: "接收人企业账号" }).fill(recipient);
  await dialog.getByRole("button", { name: "生成链接", exact: true }).click();
  await dialog.getByRole("alert").filter({ hasText: "资源不存在或无访问权限" }).waitFor();
  assert.equal((await get(owner, shares)).length, 0);
  passed("生成链接时拒绝无资料权限的接收人");

  await change(owner, "put", "/api/libraries/" + library + "/members", { userId: recipientId, role: "READER", canDownload: false });
  await dialog.getByRole("button", { name: "生成链接", exact: true }).click();
  const linkInput = dialog.getByRole("textbox", { name: "分享链接地址" });
  await linkInput.waitFor();
  const link = await linkInput.inputValue();
  const token = new URL(link).hash.slice(7);
  assert.ok(/^[A-Za-z0-9_-]{43}$/.test(token), "link contains a fragment token");
  assert.equal(new URL(link).search, "");
  await dialog.getByRole("button", { name: /^完\s*成$/ }).click();
  await linkInput.waitFor({ state: "detached" });
  await dialog.getByText(recipient, { exact: true }).waitFor();
  const [issued] = await get(owner, shares);
  assert.equal(Date.parse(issued.expiresAt) - Date.parse(issued.createdAt), 3600000);
  passed("资料阅读页生成单人链接，关闭一次性展示后仅保留管理记录");

  const client = await sender.context().browser().newPage({ viewport: { width: 390, height: 844 } });
  try {
    let urlContainsToken = false;
    client.on("request", (request) => {
      if (request.url().includes(token) || (request.headers().referer || "").includes(token)) urlContainsToken = true;
    });
    await client.goto(link);
    await client.getByText("请使用分享人指定的企业账号登录", { exact: true }).waitFor();
    const csrfResponse = await client.request.get(new URL("/api/auth/csrf", link).href);
    const csrf = await csrfResponse.json();
    const anonymous = await client.request.post(new URL("/api/document-shares/resolve", link).href, {
      headers: { [csrf.headerName]: csrf.token }, data: { token },
    });
    assert.equal(anonymous.status(), 401);
    assert.equal((await anonymous.json()).content, undefined);
    await loginUi(client, editorName);
    await client.getByText("此链接不可用。请检查当前账号，或联系分享人。", { exact: true }).waitFor();
    assert.equal(await client.locator(".shared-document-text").count(), 0);
    passed("TC-052-02 匿名请求返回401；链接转发给同样有资料权限的其他账号时也无法打开正文");

    await client.getByRole("button", { name: "切换账号", exact: true }).click();
    await client.getByLabel("账号", { exact: true }).waitFor();
    const resolve = client.waitForResponse((r) => r.url().endsWith("/api/document-shares/resolve") && r.status() === 200);
    await loginUi(client, recipient);
    const response = await resolve;
    assert.equal(response.headers()["cache-control"], "no-store");
    const preview = await response.json();
    assert.equal(preview.content, title + "正文");
    assert.equal(preview.documentId, undefined);
    assert.equal(preview.objectKey, undefined);
    const check = await client.waitForResponse(r => r.url().endsWith("/api/document-shares/status") && r.status() === 200);
    assert.equal(check.headers()["cache-control"], "no-store");
    assert.deepEqual(await check.json(), { documentVersion: preview.documentVersion });
    const event = (await get(owner, "/api/admin/audit")).filter(row =>
      row.action === "DOCUMENT_SHARE_OPENED" && row.resourceId === issued.id);
    assert.equal(event.length, 1);
    assert.equal(event[0].actor, recipient);
    await client.locator(".shared-document-text").getByText(title + "正文", { exact: true }).waitFor();
    assert.equal(!urlContainsToken, true, "requests do not include the share token in URL or Referer");
    const persisted = await client.evaluate(({ token, title }) => {
      const values = JSON.stringify([Object.entries(localStorage), Object.entries(sessionStorage)]);
      return values.includes(token) || values.includes(title + "正文");
    }, { token, title });
    assert.equal(persisted, false);
    assert.deepEqual(await client.evaluate(() => ({ viewport: innerWidth, document: document.documentElement.scrollWidth })),
      { viewport: 390, document: 390 });
    await client.screenshot({ path: path.join(root, "docs/evidence/document-share-mobile.png"), animations: "disabled" });
    passed("TC-052-01 一小时链接仅向指定接收人提供只读范围；访问入审计；状态检查无正文，响应禁止缓存");

    const endpoint = "**/api/document-shares/status";
    const failCheck = route => route.fulfill({ status: 503, contentType: "application/json", body: '{"message":"fixture unavailable"}' });
    await client.route(endpoint, failCheck);
    await client.getByText("暂时无法打开链接，请重新检查。", { exact: true }).waitFor({ timeout: 12000 });
    assert.equal(await client.locator(".shared-document-text").count(), 0);
    await client.unroute(endpoint, failCheck);
    await client.getByRole("button", { name: "重新检查权限", exact: true }).click();
    await client.locator(".shared-document-text").waitFor();
    passed("权限状态服务临时故障时隐藏内容，重新验权成功后可恢复预览");

    await change(owner, "delete", "/api/libraries/" + library + "/members/" + recipientId);
    await client.getByText("此链接不可用。请检查当前账号，或联系分享人。", { exact: true }).waitFor({ timeout: 12000 });
    assert.equal(await client.locator(".shared-document-text").count(), 0);
    passed("撤掉接收人的资料权限后，打开中的页面无需刷新即可清除正文");

    await change(owner, "put", "/api/libraries/" + library + "/members", { userId: recipientId, role: "READER", canDownload: false });
    await client.getByRole("button", { name: "重新检查权限", exact: true }).click();
    await client.locator(".shared-document-text").waitFor();
    const recheckDenied = client.waitForResponse(r => r.url().endsWith("/api/document-shares/status") && r.status() === 404);
    await dialog.getByRole("button", { name: "撤销链接", exact: true }).click();
    await sender.locator(".ant-popover:visible").getByRole("button", { name: "确认撤销", exact: true }).click();
    await dialog.getByText("已撤销", { exact: true }).waitFor();
    await recheckDenied;
    await client.getByText("此链接不可用。请检查当前账号，或联系分享人。", { exact: true }).waitFor({ timeout: 12000 });
    assert.equal(await client.locator(".shared-document-text").count(), 0);
    const afterRevoke = await client.evaluate(({ token, title }) => {
      const values = JSON.stringify([Object.entries(localStorage), Object.entries(sessionStorage)]);
      return values.includes(token) || values.includes(title + "正文");
    }, { token, title });
    assert.equal(afterRevoke, false);
    await client.reload();
    await client.getByText("此链接不可用。请检查当前账号，或联系分享人。", { exact: true }).waitFor();
    assert.equal(await client.locator(".shared-document-text").count(), 0);
    await client.getByRole("button", { name: "返回工作台", exact: true }).click();
    await client.getByRole("navigation", { name: "主导航" }).waitFor();
    assert.equal(new URL(client.url()).hash, "");
    passed("TC-052-03 撤销后打开页自动清除正文，重放仍被拒绝，浏览器持久存储无正文");
  } finally {
    await client.close();
  }
  report("document-share-acceptance", { browser: "Microsoft Edge", database: "MySQL 8", cases: ["TC-052-01", "TC-052-02", "TC-052-03"] });
}

run(async () => {
  try {
    await main();
  } catch (error) {
    throw new Error(String(error.stack || error).replace(/#share=[A-Za-z0-9_-]{43}/g, "#share=[redacted]"));
  }
}, "document-share");
