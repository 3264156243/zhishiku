const { fs, path, root, assert, setup, openUi, login, get, change, until, password, passed, report, run } =
  require("./governance-e2e-support.cjs");

const name = "pilot-document-flow";
const app = "http://127.0.0.1:5174";
const titlePrefix = "试用验收";
const searchWord = "验收正文示例";
const returnReason = "请核对原文与标题后重新送审";
const files = [
  { title: titlePrefix + "文本", name: titlePrefix + "文本.txt", mimeType: "text/plain",
    buffer: Buffer.from(searchWord + "用于校对原始文本。\n") },
  { title: titlePrefix + "指南", name: titlePrefix + "指南.md", mimeType: "text/markdown",
    buffer: Buffer.from("# 内测操作指南\n\n请按步骤核对资料。\n") },
  { title: titlePrefix + "图片", name: titlePrefix + "图片.png", mimeType: "image/png",
    buffer: fs.readFileSync(path.join(root, ".local/parser-fixtures/无字照片.png")) },
  { title: titlePrefix + "手册", name: titlePrefix + "手册.pdf", mimeType: "application/pdf",
    buffer: fs.readFileSync(path.join(root, ".local/parser-fixtures/文字.pdf")) },
];

const button = (page, label) => ["知识库", "搜索资料", "审核中心"].includes(label)
  ? page.locator('nav[aria-label="主导航"]').getByRole("button", { name: label, exact: true })
  : page.getByRole("button", { name: label, exact: true });
const closeDocument = (page) => page.locator(".ant-drawer-close").click();

async function addMember(owner, library, username, displayName, role) {
  await change(owner, "post", "/api/admin/users", { username, displayName, password });
  const user = (await get(owner, "/api/admin/users")).find((item) => item.username === username);
  await change(owner, "put", "/api/libraries/" + library + "/members", {
    userId: user.id, role, canDownload: false,
  });
  return { id: user.id, username, ...await login(username, password) };
}

async function openMember(browser, username) {
  const page = await browser.newPage();
  await page.goto(app);
  await page.getByLabel("账号", { exact: true }).fill(username);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: /^登\s*录$/ }).click();
  return page;
}

async function search(page, term, count) {
  await page.getByPlaceholder("输入文档标题或正文关键词").fill(term);
  await page.getByRole("button", { name: /^搜\s*索$/ }).click();
  await page.getByText("找到 " + count + " 份资料", { exact: true }).waitFor();
}

async function main() {
  const { owner, editor, editorName, library } = await setup("pilot");
  const reviewer = await addMember(owner, library, "qa_pilot_reviewer", "内测审核员", "REVIEWER");
  const reader = await addMember(owner, library, "qa_pilot_reader", "内测阅读者", "READER");
  const ownerPage = await openUi();
  const browser = ownerPage.context().browser();
  const authorPage = await openMember(browser, editorName);
  const reviewerPage = await openMember(browser, reviewer.username);
  const readerPage = await openMember(browser, reader.username);
  const listUrl = "/api/libraries/" + library + "/documents";
  const reviewList = reviewerPage.getByRole("region", { name: "审核列表" });

  await button(authorPage, "知识库").click();
  await authorPage.getByRole("button", { name: /提醒策略验证库/ }).click();
  await authorPage.locator(".upload-panel input[type=file]").setInputFiles(files.map(
    ({ name: filename, mimeType, buffer }) => ({ name: filename, mimeType, buffer })));
  let documents;
  await until(async () => {
    documents = await get(editor, listUrl);
    assert.ok(documents.every((item) => item.parseState !== "FAILED"));
    return documents.length === files.length && documents.every((item) => item.parseState === "READY");
  }, "four original files ready");
  for (const file of files) {
    file.id = documents.find((item) => item.title === file.title).id;
    file.url = "/api/documents/" + file.id;
  }
  const [txt, md, photo, pdf] = files;
  assert.equal((await get(editor, photo.url)).content, "");
  passed("编辑在网页批量导入 TXT、Markdown、PNG 和 PDF，四份资料均处理完成");

  await button(readerPage, "搜索资料").click();
  await search(readerPage, titlePrefix, 0);
  for (const file of files) {
    await button(authorPage, file.title).click();
    await button(authorPage, "审核进度与联系人").click();
    await authorPage.getByText(/可审核此资料.*内测审核员/).waitFor();
    const documentRequest = "**" + file.url;
    let delayed = false;
    let armed = file === txt;
    let release;
    const resumed = new Promise((resolve) => { release = resolve; });
    const delayFirstRefresh = async (route) => {
      if (!armed || route.request().method() !== "GET") return route.continue();
      armed = false;
      const response = await route.fetch();
      delayed = true;
      await resumed;
      await route.fulfill({ response });
    };
    if (armed) await authorPage.route(documentRequest, delayFirstRefresh);
    try {
      await button(authorPage, "提交审核").click();
      if (file === txt) await until(async () => delayed, "delayed detail refresh");
      await authorPage.getByText(/可处理本次审核.*内测审核员/).waitFor();
      assert.equal(await button(authorPage, "批准发布").count(), 0);
      await closeDocument(authorPage);
      release();
      if (file === txt) {
        await authorPage.getByText("已提交审核", { exact: true }).waitFor();
        await authorPage.locator(".ant-drawer-mask").waitFor({ state: "hidden" });
      }
    } finally {
      release();
      if (file === txt) await authorPage.unroute(documentRequest, delayFirstRefresh);
    }
  }
  await readerPage.reload();
  await button(readerPage, "搜索资料").click();
  await search(readerPage, titlePrefix, 0);
  assert.equal((await reader.context.get(photo.url)).status(), 404);
  passed("提交人可见独立审核员且无自审入口，草稿和待审资料对读者均不可检索，延迟响应不会重开详情");

  await button(reviewerPage, "审核中心").click();
  const openReview = (file) => button(reviewList.locator(".review-entry").filter({ hasText: file.title }), "打开审核").click();
  await openReview(txt);
  await button(reviewerPage, "退回草稿").click();
  const reject = reviewerPage.getByRole("dialog", { name: "退回草稿" });
  await reject.getByLabel("退回原因").fill(returnReason);
  await button(reject, "确认退回").click();
  await reject.waitFor({ state: "hidden" });
  await closeDocument(reviewerPage);
  await button(authorPage, "审核中心").click();
  await authorPage.getByText("我提交的", { exact: true }).click();
  const returned = authorPage.locator(".review-entry").filter({ hasText: txt.title });
  await returned.getByText("退回原因：" + returnReason, { exact: true }).waitFor();
  await button(returned, "查看资料").click();
  await button(authorPage, "审核进度与联系人").click();
  await button(authorPage, "提交审核").click();
  await authorPage.getByText(/可处理本次审核.*内测审核员/).waitFor();
  await closeDocument(authorPage);
  passed("审核员退回 TXT，编辑从审核中心核对原因并重新提交");

  for (const file of files) {
    await openReview(file);
    await button(reviewerPage, "批准发布").click();
    await reviewerPage.getByText("已发布", { exact: true }).first().waitFor();
    await closeDocument(reviewerPage);
    await reviewList.locator(".review-entry").filter({ hasText: file.title }).waitFor({ state: "hidden" });
  }
  await readerPage.reload();
  await button(readerPage, "搜索资料").click();
  await search(readerPage, titlePrefix, 4);
  await search(readerPage, searchWord, 1);
  const textResult = readerPage.getByRole("article", { name: txt.title });
  await textResult.getByText("正文命中", { exact: true }).waitFor();
  assert.equal(await textResult.getByText(txt.buffer.toString().trim(), { exact: true }).count(), 0);
  await button(textResult, txt.title).click();
  assert.equal(await readerPage.locator(".source-text").textContent(), txt.buffer.toString());
  await closeDocument(readerPage);
  passed("审核员发布四份资料，读者可按标题和正文检索，TXT 正文在预览中展示");

  await search(readerPage, md.title, 1);
  await button(readerPage, md.title).click();
  await readerPage.getByRole("heading", { name: "内测操作指南", exact: true }).waitFor();
  await readerPage.getByText("Markdown 源码", { exact: true }).click();
  assert.equal(await readerPage.locator(".source-text").textContent(), md.buffer.toString());
  await closeDocument(readerPage);
  await search(readerPage, pdf.title, 1);
  await button(readerPage, pdf.title).click();
  const pdfImage = readerPage.getByRole("img", { name: pdf.name + " 第1页" });
  await pdfImage.waitFor();
  await until(() => pdfImage.evaluate((item) => item.complete && item.naturalWidth > 0), "rendered PDF page");
  await closeDocument(readerPage);
  await search(readerPage, photo.title, 1);
  const photoResult = readerPage.getByRole("article", { name: photo.title });
  assert.equal(await photoResult.getByText("正文命中", { exact: true }).count(), 0);
  await button(photoResult, photo.title).click();
  const image = readerPage.getByRole("img", { name: photo.name, exact: true });
  await image.waitFor();
  await until(() => image.evaluate((item) => item.complete && item.naturalWidth > 0), "rendered photo");
  assert.equal(await button(readerPage, "下载原文件").isDisabled(), true);
  for (const file of files) {
    assert.equal((await reader.context.post(file.url + "/download", { headers: reader.headers })).status(), 403);
    const downloaded = await editor.context.post(file.url + "/download", { headers: editor.headers });
    assert.equal(downloaded.status(), 200);
    assert.deepEqual(await downloaded.body(), file.buffer);
  }
  passed("Markdown 排版和源码、PDF 页图及无文字 PNG 均可预览；阅读者不能下载，有下载权的编辑可取回四份原始文件");

  assert.equal((await get(reader, listUrl)).length, files.length);
  await change(owner, "delete", "/api/libraries/" + library + "/members/" + reader.id);
  for (const file of files) {
    assert.equal((await reader.context.get(file.url)).status(), 404);
    assert.equal((await reader.context.post(file.url + "/download", { headers: reader.headers })).status(), 404);
  }
  for (const file of [photo, pdf]) {
    assert.equal((await reader.context.post(file.url + "/preview?revision=1", { headers: reader.headers })).status(), 404);
  }
  assert.equal((await reader.context.get(listUrl)).status(), 404);
  await image.waitFor({ state: "hidden", timeout: 10000 });
  await readerPage.getByText("找到 0 份资料", { exact: true }).waitFor({ timeout: 10000 });
  assert.equal(await photoResult.count(), 0);
  await search(readerPage, titlePrefix, 0);
  assert.equal((await get(reader, "/api/search/fulltext?q=" + encodeURIComponent(searchWord))).total, 0);
  passed("撤销库成员后，同一会话失去列表、检索、详情、预览和下载访问，已打开的预览关闭");

  report(name, {
    browser: "Microsoft Edge",
    processor: "Local Python and RapidOCR",
    formats: ["TXT", "Markdown", "PNG", "PDF"],
    environment: "Local Windows integration environment",
  });
}

run(main, name);

