const { path, root, assert, setup, openUi, get, change, password, passed, report, run } =
  require("./governance-e2e-support.cjs");

async function main() {
  const { owner, editor, editorId, editorName, library } = await setup("review");
  const title = "知识发布审核验证";
  const reason = "请校对编号 <核对后送审>";
  const document = await editor.context.post(`/api/libraries/${library}/documents`, {
    headers: editor.headers,
    multipart: { file: { name: title + ".txt", mimeType: "text/plain", buffer: Buffer.from("发布审核专项正文") } },
  });
  assert.equal(document.status(), 200);
  const { id } = await document.json();
  const url = `/api/documents/${id}`;
  const reviewerPage = await openUi();
  const authorPage = await reviewerPage.context().browser().newPage({ viewport: { width: 390, height: 844 } });
  try {
    await authorPage.goto("http://127.0.0.1:5174");
    await authorPage.getByLabel("账号", { exact: true }).fill(editorName);
    await authorPage.getByLabel("密码", { exact: true }).fill(password);
    await authorPage.getByRole("button", { name: /^登\s*录$/ }).click();
    await authorPage.getByRole("button", { name: "知识库", exact: true }).click();
    await authorPage.getByRole("button", { name: /提醒策略验证库/ }).click();
    await authorPage.getByRole("button", { name: title, exact: true }).click();
    await authorPage.getByText(/可审核此资料.*系统管理员/).waitFor();
    await authorPage.getByRole("button", { name: "提交审核", exact: true }).click();
    await authorPage.getByText(/可处理本次审核.*系统管理员/).waitFor();
    assert.equal(await authorPage.getByRole("button", { name: "批准发布", exact: true }).count(), 0);
    assert.deepEqual((await get(editor, "/api/reviews")).items, []);
    assert.equal((await get(owner, "/api/search/fulltext?q=" + encodeURIComponent(title))).total, 0);
    await authorPage.locator(".ant-drawer-close").click();
    passed("送审人看到审核人提示，待审文档不进入搜索且不能自审");

    await reviewerPage.getByRole("button", { name: "审核中心", exact: true }).click();
    await reviewerPage.getByRole("button", { name: "打开审核", exact: true }).click();
    await reviewerPage.getByRole("button", { name: "退回草稿", exact: true }).click();
    const modal = reviewerPage.getByRole("dialog", { name: "退回草稿", exact: true });
    assert.equal(await modal.getByRole("button", { name: "确认退回", exact: true }).isDisabled(), true);
    await modal.getByLabel("退回原因").fill(reason);
    await modal.getByRole("button", { name: "确认退回", exact: true }).click();
    await modal.waitFor({ state: "hidden" });
    await reviewerPage.locator(".ant-drawer-close").click();
    await reviewerPage.getByText("当前没有可由你处理的审核").waitFor();
    passed("审核人从集中列表退回，网页要求原因并刷新待审状态");

    await authorPage.getByRole("button", { name: "审核中心", exact: true }).click();
    await authorPage.getByText("我提交的", { exact: true }).click();
    await authorPage.getByText("退回原因：" + reason, { exact: true }).waitFor();
    assert.ok(await authorPage.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    await authorPage.screenshot({ path: path.join(root, "docs/evidence/review-center-mobile.png"), animations: "disabled" });
    await authorPage.getByRole("button", { name: "查看资料", exact: true }).click();
    await authorPage.getByText(reason, { exact: true }).waitFor();
    await authorPage.getByRole("button", { name: "提交审核", exact: true }).click();
    await authorPage.getByText(/可处理本次审核.*系统管理员/).waitFor();
    await authorPage.locator(".ant-drawer-close").click();
    await reviewerPage.getByRole("button", { name: /^刷\s*新$/ }).click();
    await reviewerPage.getByRole("button", { name: "打开审核", exact: true }).click();
    await reviewerPage.getByRole("button", { name: "批准发布", exact: true }).click();
    await reviewerPage.getByText("已发布", { exact: true }).first().waitFor();
    assert.equal((await get(owner, "/api/search/fulltext?q=" + encodeURIComponent(title))).total, 1);
    await reviewerPage.locator(".ant-drawer-close").click();
    passed("提交人从手机查看原因并重投，审核通过后进入搜索");

    const current = await get(editor, url);
    const created = await editor.context.post(url + "/versions", {
      headers: editor.headers,
      multipart: { currentVersion: String(current.version), note: "修订说明",
        file: { name: "修订资料.txt", mimeType: "text/plain", buffer: Buffer.from("新修订专项正文") } },
    });
    assert.equal(created.status(), 200);
    const { number } = await created.json();
    await change(editor, "post", `${url}/versions/${number}/transition`, { action: "submit", version: 0 });
    await reviewerPage.getByRole("button", { name: /^刷\s*新$/ }).click();
    await reviewerPage.getByText(/修订 V2/).waitFor();
    await reviewerPage.screenshot({ path: path.join(root, "docs/evidence/review-center-desktop.png"), animations: "disabled" });
    await reviewerPage.getByRole("button", { name: "打开审核", exact: true }).click();
    const version = reviewerPage.getByRole("dialog", { name: "审阅修订 V" + number, exact: true });
    await version.getByRole("button", { name: "退回修订", exact: true }).click();
    const revisionReason = reviewerPage.getByRole("dialog", { name: "退回修订", exact: true });
    await revisionReason.getByLabel("退回原因").fill("补充修订依据");
    await revisionReason.getByRole("button", { name: "确认退回", exact: true }).click();
    await revisionReason.waitFor({ state: "hidden" });
    const mine = await get(editor, "/api/reviews?view=mine");
    assert.equal(mine.items[0].revision, number);
    assert.equal(mine.items[0].reason, "补充修订依据");
    assert.equal((await get(owner, url)).content, "发布审核专项正文");
    await change(owner, "delete", `/api/libraries/${library}/members/${editorId}`);
    assert.deepEqual((await get(editor, "/api/reviews?view=mine")).items, []);
    passed("修订队列直达指定版本，退回保留旧发布版，撤权隐藏旧原因");
    report("review-center");
  } finally {
    await authorPage.close();
  }
}

run(main, "review-center");
