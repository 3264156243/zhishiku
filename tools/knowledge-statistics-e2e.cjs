const {
  fs,
  path,
  root,
  assert,
  setup,
  get,
  change,
  openUi,
  until,
  passed: record,
  report,
  run,
} = require("./governance-e2e-support.cjs");
const crypto = require("crypto");
function passed(name) {
  record(name);
  console.log("Knowledge statistics: " + name);
}
async function main() {
  const { owner, editor, editorId, library } = await setup("statistics");
  const original = Buffer.concat([
    Buffer.from("statisticsbrowserfixture\n"),
    Buffer.alloc(270000, 97),
  ]);
  const uploaded = await editor.context.post(
    `/api/libraries/${library}/documents`,
    {
      headers: editor.headers,
      multipart: {
        file: {
          name: "statisticsbrowserfixture.txt",
          mimeType: "text/plain",
          buffer: original,
        },
      },
    },
  );
  assert.equal(uploaded.status(), 200);
  const document = (await uploaded.json()).id;
  await change(editor, "post", `/api/documents/${document}/transition`, {
    version: 0,
    action: "submit",
  });
  await change(owner, "post", `/api/documents/${document}/transition`, {
    version: 1,
    action: "approve",
  });
  for (const [name, pending] of [
    ["draft", false],
    ["pending", true],
  ]) {
    const r = await editor.context.post(`/api/libraries/${library}/documents`, {
      headers: editor.headers,
      multipart: {
        file: {
          name: name + ".txt",
          mimeType: "text/plain",
          buffer: Buffer.from(name),
        },
      },
    });
    assert.equal(r.status(), 200);
    if (pending)
      await change(
        editor,
        "post",
        `/api/documents/${(await r.json()).id}/transition`,
        { version: 0, action: "submit" },
      );
  }
  const foreign = (
    await (
      await change(editor, "post", "/api/libraries", {
        name: "不应显示的外部统计库",
        description: "隔离数据",
      })
    ).json()
  ).id;
  let asset = await get(
    owner,
    `/api/statistics/assets?libraryId=${library}&days=30`,
  );
  assert.equal(asset.documents, 3);
  assert.equal(asset.published, 1);
  assert.equal(asset.pending, 1);
  assert.equal(asset.drafts, 1);
  assert.equal(asset.bytes, original.length + 12);
  assert.equal(
    (
      await owner.context.get(`/api/statistics/assets?libraryId=${foreign}`)
    ).status(),
    404,
  );
  assert.equal((await get(owner, "/api/statistics/assets")).libraries, 1);
  assert.equal(
    (
      await editor.context.get(`/api/statistics/assets?libraryId=${library}`)
    ).status(),
    404,
  );
  passed(
    "真实导入、审核与草稿形成可对账资产；普通读者和无阅读授权的管理员不能统计目标库",
  );
  await get(
    owner,
    `/api/search/fulltext?mode=exact&libraryId=${library}&q=statisticsbrowserfixture`,
  );
  await get(
    editor,
    `/api/search/fulltext?mode=exact&libraryId=${library}&q=privatesearchshouldnotappear`,
  );
  await get(
    owner,
    `/api/search/fulltext?mode=exact&libraryId=${library}&q=statisticsbrowserfixture&page=2`,
  );
  await get(
    owner,
    "/api/search/fulltext?mode=exact&q=statisticsbrowserfixture",
  );
  const c = await (
    await change(editor, "post", "/api/conversations", {
      libraryId: library,
      title: "员工私有会话不得出现在统计",
    })
  ).json();
  const requestId = crypto.randomUUID();
  const body = { version: 0, requestId, question: "statisticsbrowserfixture" };
  await change(editor, "post", `/api/conversations/${c.id}/turns`, body);
  await change(editor, "post", `/api/conversations/${c.id}/turns`, body);
  const usage = await get(
    owner,
    `/api/statistics/usage?libraryId=${library}&days=30`,
  );
  assert.equal(usage.searches, 2);
  assert.equal(usage.zeroResults, 1);
  assert.equal(usage.questions, 1);
  assert.equal(usage.citedQuestions, 1);
  assert.equal(usage.dailyActive, 2);
  assert.equal(usage.weeklyActive, 2);
  assert.equal(usage.monthlyActive, 2);
  const encoded = JSON.stringify(usage);
  assert.ok(
    !encoded.includes("privatesearchshouldnotappear") &&
      !encoded.includes("员工私有会话") &&
      !encoded.includes("actorId") &&
      !encoded.includes('"question":') &&
      !encoded.includes('"answer":') &&
      !encoded.includes('"conversationId":'),
  );
  passed(
    "指定库检索、零结果、问答与去重活跃真实记录；分页、全局检索、内部检索和问答重放不增计",
  );
  const page = await openUi(),
    errors = [];
  page.on("pageerror", (e) => errors.push(e.message));
  await page.getByRole("button", { name: "账号菜单", exact: true }).waitFor();
  await page.locator(".nav-secondary>summary").click();
  await page
    .getByRole("navigation", { name: "主导航" })
    .getByRole("button", { name: "知识统计", exact: true })
    .click();
  const assetsSummary = page.locator('dl[aria-label="资产汇总"]');
  await assetsSummary.waitFor();
  assert.equal(
    await assetsSummary
      .locator("div")
      .filter({ has: page.locator("dt").filter({ hasText: /^可见资料$/ }) })
      .locator("dd")
      .innerText(),
    "3",
  );
  const table = page
    .locator(".statistics-table")
    .filter({
      has: page.getByRole("heading", { name: "按知识库盘点", exact: true }),
    });
  await table.getByRole("row").filter({ hasText: "提醒策略验证库" }).waitFor();
  assert.equal(
    await page.getByText("不应显示的外部统计库", { exact: true }).count(),
    0,
  );
  assert.equal(
    await page.getByText("这是当前权限下的资产快照", { exact: false }).count(),
    0,
  );
  await page.getByText("统计口径", { exact: true }).click();
  await page.getByText("这是当前权限下的资产快照", { exact: false }).waitFor();
  await page.getByText("统计口径", { exact: true }).click();
  passed(
    "知识统计真实资产页面可浏览分布和按库对账，口径默认折叠，外部库名不出现",
  );
  await page.getByRole("tab", { name: "检索与问答", exact: true }).click();
  await page.locator('dl[aria-label="检索问答汇总"]').waitFor();
  await page.getByText(/记录始于/).waitFor();
  const usageTable = page.locator(".statistics-table");
  assert.equal(
    await usageTable
      .getByText("privatesearchshouldnotappear", { exact: false })
      .count(),
    0,
  );
  await page.getByText("近7天", { exact: true }).click();
  await until(
    async () =>
      (await page.locator(".statistics-table tbody tr[data-row-key]").count()) === 7,
    "seven daily usage rows",
  );
  await page.getByText("未采集", { exact: true }).first().waitFor();
  await page.screenshot({
    path: path.join(root, "docs/evidence/knowledge-statistics-usage.png"),
    animations: "disabled",
  });
  passed("汇总页展示真实请求、引用和活跃去重数，7天筛选生效，不暴露员工明细");
  await page.getByRole("tab", { name: "知识资产", exact: true }).click();
  await assetsSummary.waitFor();
  const scopedResponse = () => page.waitForResponse((response) => {
    const url = new URL(response.url());
    return url.pathname === "/api/statistics/assets" &&
      url.searchParams.get("libraryId") === String(library) &&
      url.searchParams.get("days") === "7" && response.ok();
  });
  let response = scopedResponse();
  await table.getByRole("button", { name: "查看统计", exact: true }).click();
  await response;
  await assetsSummary.waitFor();
  response = scopedResponse();
  await page.getByRole("button", { name: "刷新统计", exact: true }).click();
  assert.equal((await (await response).json()).documents, 3);
  await page.screenshot({
    path: path.join(root, "docs/evidence/knowledge-statistics-desktop.png"),
    animations: "disabled",
  });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  );
  await page.screenshot({
    path: path.join(root, "docs/evidence/knowledge-statistics-mobile.png"),
    fullPage: true,
    animations: "disabled",
  });
  await page.setViewportSize({ width: 1440, height: 1000 });
  passed("按库筛选、手动刷新与390px视口可用，表格内部滚动，不扩大页面宽度");
  const unavailable = (route) =>
    route.fulfill({
      status: 503,
      contentType: "application/json",
      body: '{"message":"fixture unavailable"}',
    });
  await page.route("**/api/statistics/assets?*", unavailable);
  await page.getByRole("button", { name: "刷新统计", exact: true }).click();
  await page.getByText("统计读取失败，旧数据已隐藏", { exact: true }).waitFor();
  assert.equal(await assetsSummary.count(), 0);
  await page.unroute("**/api/statistics/assets?*", unavailable);
  await page.getByRole("button", { name: "重新读取", exact: true }).click();
  await assetsSummary.waitFor();
  passed("统计故障时隐藏旧汇总与图表，重试后恢复");
  const doc = await get(owner, `/api/documents/${document}`);
  await change(owner, "put", `/api/documents/${document}/access`, {
    restricted: true,
    userIds: [editorId],
    version: doc.version,
  });
  await page.getByRole("button", { name: "刷新统计", exact: true }).click();
  await until(
    async () =>
      (await assetsSummary
        .locator("div")
        .filter({ has: page.locator("dt").filter({ hasText: /^可见资料$/ }) })
        .locator("dd")
        .innerText()) === "2",
    "ACL counts refreshed",
  );
  asset = await get(owner, `/api/statistics/assets?libraryId=${library}`);
  assert.equal(asset.bytes, 12);
  assert.equal(asset.effective, 0);
  passed("收紧文档白名单后计数和原件大小同步收缩，不留下受限资料数量或大小");
  await page
    .getByRole("navigation", { name: "主导航" })
    .getByRole("button", { name: "搜索资料", exact: true })
    .click();
  await page.getByText("高级筛选", { exact: true }).click();
  const select = page.getByRole("combobox", {
    name: "搜索知识库",
    exact: true,
  });
  await select.focus();
  await select.press("ArrowDown");
  await page
    .locator(".ant-select-dropdown:visible")
    .getByText("提醒策略验证库", { exact: true })
    .click();
  const tracked = [];
  page.on("response", (response) => {
    const url = new URL(response.url());
    if (
      url.pathname === "/api/search/fulltext" &&
      url.searchParams.get("libraryId") === String(library) &&
      response.status() === 200
    )
      tracked.push(response.request().headers()["x-statistics-request-id"]);
  });
  await page
    .getByLabel("搜索关键词", { exact: true })
    .fill("statisticsbrowserfixture");
  await page
    .getByRole("region", { name: "资料搜索" })
    .getByRole("button", { name: /^搜\s*索$/ })
    .click();
  await until(
    async () => tracked.length >= 3,
    "two real automatic search refreshes",
  );
  assert.ok(tracked[0] && tracked.every((key) => key === tracked[0]));
  assert.equal(
    (await get(owner, `/api/statistics/usage?libraryId=${library}`)).searches,
    3,
  );
  await page
    .getByRole("region", { name: "资料搜索" })
    .getByRole("button", { name: /^搜\s*索$/ })
    .click();
  await until(
    async () => tracked.some((key) => key !== tracked[0]),
    "manual repeat gets new key",
  );
  const finalUsage = await get(
    owner,
    `/api/statistics/usage?libraryId=${library}`,
  );
  assert.equal(finalUsage.searches, 4);
  passed(
    "真实搜索页连续自动刷新使用同一标识，只计一次；主动再次搜索才增加计数",
  );
  assert.deepEqual(errors, []);
  fs.writeFileSync(
    path.join(root, ".local/knowledge-statistics-fixture.json"),
    JSON.stringify({
      library,
      document,
      conversation: c.id,
      searches: finalUsage.searches,
      zeroResults: finalUsage.zeroResults,
      questions: 1,
    }),
  );
  report("knowledge-statistics");
}
run(main, "knowledge-statistics");
