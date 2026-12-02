const { path, root, assert, setup, openUi, upload, get, change, password, passed, report, run } =
  require("./governance-e2e-support.cjs");

async function loginUi(page, username) {
  await page.getByLabel("账号", { exact: true }).fill(username);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: /^登\s*录$/ }).click();
}

async function main() {
  const { owner, editor, library } = await setup("comments");
  const title = "资料协作验证";
  const taggedText = "<b>讨论正文按文本显示</b>";
  const doc = await upload(editor, owner, library, title);
  const libraryName = (await get(owner, "/api/libraries")).find((item) => item.id === library).name;
  const comments = "/api/documents/" + doc + "/comments";
  const recipient = "qa_comment_target";
  await change(owner, "post", "/api/admin/users",
    { username: recipient, displayName: "评论接收人", password });
  const recipientId = (await get(owner, "/api/admin/users")).find((item) => item.username === recipient).id;

  const sender = await openUi();
  await sender.getByRole("button", { name: "知识库", exact: true }).click();
  await sender.getByRole("button", { name: new RegExp(libraryName) }).click();
  await sender.getByRole("button", { name: title, exact: true }).click();
  await sender.getByRole("button", { name: "资料评论", exact: true }).click();
  const modal = sender.getByRole("dialog", { name: "资料评论", exact: true });
  await modal.getByLabel("评论内容", { exact: true }).fill(taggedText);
  await modal.getByLabel("提及企业账号（选填）", { exact: true }).fill(recipient);
  await modal.getByRole("button", { name: "发表评论", exact: true }).click();
  await modal.getByText("有提及账号无法接收通知，请检查账号和资料阅读权限").waitFor();
  assert.equal((await get(owner, comments)).items.length, 0);
  assert.equal(await modal.getByLabel("评论内容", { exact: true }).inputValue(), taggedText);
  passed("账号无资料阅读权限时拒绝提及，评论草稿仍可修改");

  await change(owner, "put", "/api/libraries/" + library + "/members", { userId: recipientId, role: "READER", canDownload: false });
  await modal.getByLabel("提及企业账号（选填）", { exact: true }).fill(recipient + "，@" + recipient);
  await modal.getByRole("button", { name: "发表评论", exact: true }).click();
  await modal.getByRole("status").getByText("评论已发表").waitFor();
  await modal.getByText(taggedText, { exact: true }).waitFor();
  assert.equal(await modal.locator(".comment-card p b").count(), 0);
  const published = (await get(owner, comments)).items[0];
  assert.equal(published.author, "admin");
  assert.ok(Number.isFinite(Date.parse(published.createdAt)));
  passed("发表成功显示真实作者和时间，HTML 片段仅显示为文本");

  const receiver = await sender.context().browser().newPage({ viewport: { width: 390, height: 844 } });
  try {
    await receiver.goto("http://127.0.0.1:5174");
    await loginUi(receiver, recipient);
    const inboxResponse = receiver.waitForResponse((r) => r.url().endsWith("/api/comment-mentions") && r.status() === 200);
    await receiver.getByRole("button", { name: "提及通知", exact: true }).click();
    const inbox = await (await inboxResponse).json();
    assert.equal(inbox.items.length, 1);
    assert.deepEqual(Object.keys(inbox.items[0]).sort(), ["createdAt", "id"]);
    await receiver.getByText("你在一条评论中被提及", { exact: true }).waitFor();
    assert.equal(await receiver.getByText(taggedText, { exact: true }).count(), 0);
    assert.equal(await receiver.getByText(title, { exact: true }).count(), 0);
    passed("重复提及只生成一条通知，通知列表没有资料、作者或正文数据");

    await receiver.getByRole("button", { name: "查看关联评论", exact: true }).click();
    const pointed = receiver.getByRole("dialog", { name: "资料评论", exact: true });
    await pointed.getByText("通知关联的评论", { exact: true }).waitFor();
    await pointed.locator(".comment-card-highlight").getByText(taggedText, { exact: true }).waitFor();
    assert.equal(await pointed.locator(".comment-card-highlight").count(), 1);
    const box = await pointed.boundingBox();
    assert.ok(box && box.x >= 0 && box.x + box.width <= 390.1);
    await receiver.screenshot({ path: path.join(root, "docs/evidence/document-comments-mobile.png"), animations: "disabled" });
    passed("接收人从 390px 通知页打开并定位关联评论");

    await change(owner, "delete", "/api/libraries/" + library + "/members/" + recipientId);
    await pointed.waitFor({ state: "hidden", timeout: 12000 });
    await receiver.getByRole("button", { name: "查看关联评论", exact: true }).click();
    await receiver.getByText("关联评论当前不可访问。", { exact: true }).waitFor();
    assert.equal(await receiver.getByText(taggedText, { exact: true }).count(), 0);
    assert.equal(await receiver.getByText(title, { exact: true }).count(), 0);
    passed("现有会话资料撤权后关闭讨论，历史通知跳转拒绝且没有显示敏感正文");
  } catch (error) {
    await receiver.screenshot({ path: path.join(root, ".local/document-comments-receiver-failure.png") }).catch(() => {});
    throw error;
  } finally {
    await receiver.close();
  }
  report("document-comments");
}

run(main, "document-comments");
