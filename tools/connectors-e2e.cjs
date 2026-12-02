const { createHash } = require("node:crypto");
const { fs, path, root, assert, setup, openUi, get, change, passed, report, run } =
  require("./governance-e2e-support.cjs");

function writeBatch(from, body) {
  const directory = process.env.KNOWLEDGE_CONNECTOR_DIRECTORY;
  assert.ok(path.resolve(directory).startsWith(path.join(root, ".local", "connector-fixture-")));
  const entry = { id: "policy", op: "delete" };
  if (body !== undefined) {
    const file = "policy.txt";
    fs.writeFileSync(path.join(directory, file), body, "utf8");
    Object.assign(entry, { op: "upsert", file, sha256: createHash("sha256").update(body).digest("hex") });
  }
  fs.writeFileSync(path.join(directory, "changes.json"), JSON.stringify({
    source: "policy-fixture",
    from,
    to: from + 1,
    changes: [entry],
  }), "utf8");
}

async function main() {
  const { owner, editor, editorId, library } = await setup("connector");
  assert.equal(library, Number(process.env.KNOWLEDGE_CONNECTOR_LIBRARYID));
  const base = "/api/admin/connectors";
  assert.ok([403, 404].includes((await editor.context.get(base)).status()));
  await change(owner, "put", "/api/libraries/" + library + "/members",
    { userId: editorId, role: "REVIEWER", canDownload: true });
  const page = await openUi();
  await page.getByRole("button", { name: "数据源连接器", exact: true }).click();
  const sync = page.getByRole("button", { name: "同步下一批", exact: true });
  await page.getByText("可同步", { exact: true }).waitFor();
  assert.ok(!(await page.locator("body").innerText()).includes(process.env.KNOWLEDGE_CONNECTOR_DIRECTORY));
  passed("管理员可见批准的数据源和目标库，普通成员被拒绝，页面隐藏目录路径");

  const list = () => get(owner, "/api/libraries/" + library + "/documents");
  const syncAndWait = async (label) => {
    await sync.click();
    await page.getByRole("alert").filter({ hasText: label }).waitFor();
    await page.locator("button.ant-btn-loading").filter({ hasText: "同步下一批" }).waitFor({ state: "hidden" });
  };
  writeBatch(0, "企业制度第一版");
  await syncAndWait("本批同步完成");
  await page.getByText("游标 1", { exact: true }).waitFor();
  await page.getByText("新增 1", { exact: true }).waitFor();
  const created = await list();
  assert.equal(created.length, 1);
  assert.equal(created[0].status, "DRAFT");
  await syncAndWait("此批次已处理，未重复导入");
  assert.equal((await list()).length, 1);
  passed("浏览器同步创建草稿，同一批次重跑不复制资料");

  const document = "/api/documents/" + created[0].id;
  await change(owner, "post", document + "/transition", { version: 0, action: "submit" });
  await change(editor, "post", document + "/transition", { version: 1, action: "approve" });
  writeBatch(1, "企业制度第二版");
  await syncAndWait("本批同步完成");
  await page.getByText("游标 2", { exact: true }).waitFor();
  await page.getByText("修订 1", { exact: true }).waitFor();
  assert.equal((await get(owner, document)).content, "企业制度第一版");
  assert.ok((await get(owner, document + "/versions")).some(version => version.state === "DRAFT"));
  passed("修改生成修订草稿，第一版内容仍然发布");

  fs.unlinkSync(path.join(process.env.KNOWLEDGE_CONNECTOR_DIRECTORY, "changes.json"));
  await syncAndWait("同步失败");
  assert.equal((await list()).length, 1);
  assert.equal((await get(owner, base)).lastBatch.cursor, 2);
  passed("清单不可用时界面显示错误，游标和在库资料保持不变");
  await page.reload();
  await page.getByRole("button", { name: "数据源连接器", exact: true }).click();
  const failure = page.getByText("数据源故障待处理", { exact: true });
  await failure.waitFor();
  const history = page.getByRole("list").filter({ hasText: "批次游标" });
  await history.getByText("失败", { exact: true }).waitFor();
  assert.ok([403, 404].includes((await editor.context.get(base + "/runs")).status()));
  passed("同步失败写入历史，页面刷新后仍可见，普通成员无法查看");
  await page.screenshot({ path: path.join(root, "docs/evidence/connectors-history-alert.png"), fullPage: true, animations: "disabled" });

  writeBatch(1, "企业制度第二版");
  for (let i = 0; i < 19; i++) {
    assert.equal((await (await change(owner, "post", base + "/sync")).json()).replay, true);
  }
  await syncAndWait("此批次已处理，未重复导入");
  await page.getByRole("button", { name: "查看更早记录" }).click();
  await history.getByText("失败", { exact: true }).waitFor();
  await failure.waitFor();
  await page.getByRole("button", { name: "返回最新" }).click();
  await failure.waitFor();
  passed("分页能追溯更早记录，重放和翻页不会清除故障提示");

  writeBatch(2);
  await syncAndWait("本批同步完成");
  await page.getByText("回收 1", { exact: true }).waitFor();
  await failure.waitFor({ state: "hidden" });
  assert.equal((await list()).length, 0);
  assert.equal((await get(owner, "/api/libraries/" + library + "/recycle-bin"))[0].id, created[0].id);
  writeBatch(3, "已删除标识不重新导入");
  await syncAndWait("本批同步完成");
  await page.getByText("跳过 1", { exact: true }).waitFor();
  assert.equal((await list()).length, 0);
  passed("新批次提交后清除故障提示，源端删除进入回收站且同一标识不自动复活");

  await page.screenshot({ path: path.join(root, "docs/evidence/connectors-history-desktop.png"), fullPage: true, animations: "disabled" });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(root, "docs/evidence/connectors-history-mobile.png"), fullPage: true, animations: "disabled" });
  passed("同步状态及统计可在桌面及390px页面查看，无横向溢出");
  report("connectors");
}
run(main, "connectors");
