const {
  fs, path, root, password, assert, login, get, change, until,
  setup, openUi, passed: recordPassed, report, run,
} = require("./governance-e2e-support.cjs");

// This script only uses the disposable service configured by the shared helper.
// The runner owns preparation and service lifecycle; this file never resets a database.
const uiOrigin = "http://127.0.0.1:5174";
let completed = 0;
function passed(name) { recordPassed(name); console.log(`workspace check ${++completed}: ${name}`); }
function notificationButton(page) { return page.locator(".topbar").getByRole("button", { name: /^通知(?:，有未读消息)?$/ }); }
async function signIn(page, username, secret = password) {
  await page.goto(uiOrigin);
  await page.getByLabel("账号", { exact: true }).fill(username);
  assert.ok(!(await page.locator("body").innerText()).includes("使用管理员为你开通的企业账号"));
  await page.getByLabel("密码", { exact: true }).fill(secret);
  await page.getByRole("button", { name: /^登\s*录$/ }).click();
  await page.getByRole("button", { name: "账号菜单", exact: true }).waitFor();
}
async function selectOption(page, scope, label, option) {
  const field = scope.getByRole("combobox", { name: label, exact: true });
  await field.focus();
  await field.press("ArrowDown");
  await page.locator(".ant-select-dropdown:visible").getByText(option, { exact: true }).click();
  await page.locator(".ant-select-dropdown:visible").waitFor({ state: "hidden" });
}
async function setTheme(page, label, value, resolved) {
  await page.getByRole("button", { name: "账号菜单", exact: true }).click();
  await page.getByRole("menuitem", { name: /外观/ }).hover();
  await page.getByRole("menuitem", { name: label, exact: true }).click();
  await until(async () => (await page.evaluate(() => ({
    preference: localStorage.getItem("zhixu.theme"), mode: document.documentElement.dataset.theme,
  }))).preference === value && (await page.locator("html").getAttribute("data-theme")) === resolved, "theme applied");
  const menuDeadline = Date.now() + 5000;
  await until(async () => {
    const visible = await page.locator(".ant-dropdown:visible, .ant-dropdown-menu-submenu-popup:visible").count();
    if (!visible) return true;
    if (Date.now() > menuDeadline) throw new Error("主题选择完成5秒后菜单仍未关闭");
    return false;
  }, "theme menus closed");
}
async function createDocument(actor, library, title, content, extension = "txt") {
  const response = await actor.context.post(`/api/libraries/${library}/documents`, {
    headers: actor.headers,
    multipart: { file: { name: `${title}.${extension}`, mimeType: extension === "md" ? "text/markdown" : "text/plain", buffer: Buffer.from(content) } },
  });
  assert.equal(response.status(), 200);
  return (await response.json()).id;
}
async function move(actor, id, action) {
  const current = await get(actor, `/api/documents/${id}`);
  return change(actor, "post", `/api/documents/${id}/transition`, { action, version: current.version });
}
async function closeReader(page) {
  const reader = page.getByRole("dialog", { name: "阅读资料", exact: true });
  await reader.locator(".ant-drawer-close").click();
  await reader.waitFor({ state: "hidden" });
}
async function main() {
  const { owner, editor, editorId, editorName, library } = await setup("experience");
  const libraryName = (await get(owner, "/api/libraries")).find(item => item.id === library).name;
  const title = "体验收纳验证资料";
  const doc = await createDocument(editor, library, title, "# 原件预览正文\n\n保留原文件的**排版与内容**。", "md");
  await move(editor, doc, "submit"); await move(owner, doc, "approve");
  const pendingTitle = "工作台真实待审核资料";
  const pending = await createDocument(editor, library, pendingTitle, "审核工作台专项正文");
  await move(editor, pending, "submit");
  const alternateName = "qa_experience_alternate";
  await change(owner, "post", "/api/admin/users", { username: alternateName, displayName: "授权切换验证成员", password });
  const alternateId = (await get(owner, "/api/admin/users")).find(item => item.username === alternateName).id;
  await change(owner, "put", `/api/libraries/${library}/member-permissions`, { userId: alternateId, permissions: ["READ"] });
  const page = await openUi(), errors = [];
  page.on("pageerror", error => errors.push(error.message));
  const extraPages = [];
  try {
    await page.getByRole("button", { name: "账号菜单", exact: true }).waitFor();
    assert.equal(await page.getByRole("button", { name: "账号菜单", exact: true }).count(), 1);
    assert.equal(await page.locator(".sidebar .user-block").count(), 0);
    assert.equal(await page.getByRole("button", { name: "账号安全", exact: true }).count(), 0);
    const body = await page.locator("body").innerText();
    for (const text of ["本地开发环境", "开发版本 0.1", "使用管理员为你开通的企业账号"]) assert.ok(!body.includes(text));
    assert.equal(await page.locator(".nav-secondary").getAttribute("open"), null);
    passed("账号仅保留顶栏一个入口，主导航管理项默认收纳，页面无开发环境及管理员登录引导");

    const initial = await get(owner, "/api/workspace/signals");
    assert.ok(initial.incoming >= 1);
    await until(async () => (await page.locator(".workspace-metric").filter({ hasText: "待我审核" }).locator("strong").innerText()) === String(initial.incoming), "dashboard count matches API");
    await page.locator(".dashboard-todos").getByText(pendingTitle, { exact: true }).waitFor();
    assert.equal(initial.items.find(item => item.documentId === pending).kind, "REVIEW");
    passed("工作台显示真实审核接口的待办数量和资料，替换欢迎占位区");

    await setTheme(page, "深色", "dark", "dark");
    const darkBackground = await page.locator("html").evaluate(element => getComputedStyle(element).backgroundColor);
    await page.reload(); await page.getByRole("button", { name: "账号菜单", exact: true }).waitFor();
    assert.equal(await page.locator("html").getAttribute("data-theme"), "dark");
    await setTheme(page, "浅色", "light", "light");
    assert.notEqual(await page.locator("html").evaluate(element => getComputedStyle(element).backgroundColor), darkBackground);
    await page.emulateMedia({ colorScheme: "dark" });
    await setTheme(page, "跟随系统", "system", "dark");
    await page.emulateMedia({ colorScheme: "light" });
    await until(async () => (await page.locator("html").getAttribute("data-theme")) === "light", "system preference changes live");
    await page.reload(); await page.getByRole("button", { name: "账号菜单", exact: true }).waitFor();
    assert.equal(await page.evaluate(() => localStorage.getItem("zhixu.theme")), "system");
    passed("浅色、深色、跟随系统均可切换并持久保存，系统外观变化实时生效");

    await notificationButton(page).click();
    const notification = page.getByRole("dialog", { name: "通知", exact: true });
    const pendingNotice = notification.locator("li").filter({ hasText: pendingTitle });
    await pendingNotice.getByRole("button", { name: "标为已读", exact: true }).click();
    const pendingKey = initial.items.find(item => item.documentId === pending).key;
    await until(async () => (await get(owner, "/api/workspace/signals")).items.find(item => item.key === pendingKey)?.read === true, "notice marked read");
    assert.equal((await get(owner, "/api/workspace/signals")).incoming, initial.incoming);
    await notification.locator(".ant-drawer-close").click();
    passed("顶栏通知可标为已读且不错误完成审核待办，状态由服务端保存");

    const failedTitle = "通知打开失败与取消验证";
    const failedDocument = await createDocument(editor, library, failedTitle, "通知打开成功前不应标为已读");
    await move(editor, failedDocument, "submit");
    const failedKey = (await get(owner, "/api/workspace/signals")).items.find(item => item.documentId === failedDocument).key;
    await notificationButton(page).click();
    await notification.getByRole("button", { name: "刷新通知", exact: true }).click();
    const failedNotice = notification.locator("li").filter({ hasText: failedTitle });
    const documentRoute = `**/api/documents/${failedDocument}`;
    const deniedDocument = route => route.fulfill({ status: 404, contentType: "application/json", body: '{"message":"资料暂时无法访问"}' });
    await page.route(documentRoute, deniedDocument);
    await failedNotice.getByRole("button", { name: /^查\s*看$/ }).click();
    await page.getByText("资料暂时无法访问", { exact: true }).waitFor();
    assert.equal(await notification.isVisible(), true);
    assert.equal(await page.getByRole("dialog", { name: "阅读资料", exact: true }).isVisible(), false);
    assert.equal((await get(owner, "/api/workspace/signals")).items.find(item => item.key === failedKey).read, false);
    await page.unroute(documentRoute, deniedDocument);
    passed("通知打开资料返回404时保持通知抽屉和未读状态，不错误打开资料或确认已读");

    let releaseDocument, resolveFinished, capturedStatus;
    const documentGate = new Promise(resolve => { releaseDocument = resolve; });
    const documentFinished = new Promise(resolve => { resolveFinished = resolve; });
    const delayedDocument = async route => {
      try {
        const response = await route.fetch();
        capturedStatus = response.status();
        await documentGate;
        await route.fulfill({ response }).catch(() => {});
      } catch { capturedStatus = 0; await route.abort().catch(() => {}); }
      finally { resolveFinished(); }
    };
    await page.route(documentRoute, delayedDocument);
    await failedNotice.getByRole("button", { name: /^查\s*看$/ }).click();
    await until(async () => capturedStatus !== undefined, "delayed document intercepted");
    assert.equal(capturedStatus, 200);
    await notification.locator(".ant-drawer-close").click();
    await notification.waitFor({ state: "hidden" });
    releaseDocument(); await documentFinished;
    await page.unroute(documentRoute, delayedDocument);
    await page.waitForTimeout(300);
    assert.equal(await page.getByRole("dialog", { name: "阅读资料", exact: true }).isVisible(), false);
    assert.equal((await get(owner, "/api/workspace/signals")).items.find(item => item.key === failedKey).read, false);
    passed("资料请求延迟期间关闭通知会取消打开，迟到响应不能重开阅读器或把通知标为已读");

    await page.getByRole("navigation", { name: "主导航", exact: true }).getByRole("button", { name: "搜索资料", exact: true }).click();
    const search = page.getByRole("region", { name: "资料搜索", exact: true });
    assert.equal(await page.getByRole("combobox", { name: "搜索知识库", exact: true }).isVisible(), false);
    assert.equal(await page.getByRole("tab", { name: "最近搜索", exact: true }).isVisible(), false);
    await page.getByLabel("搜索关键词", { exact: true }).fill(title);
    await search.getByRole("button", { name: "搜索", exact: true }).click();
    await page.locator(".search-result").getByRole("button", { name: title, exact: true }).waitFor();
    const resultBox = await page.locator(".search-result").filter({ hasText: title }).boundingBox();
    assert.ok(resultBox && resultBox.height <= 90);
    await page.getByRole("button", { name: /高级筛选/ }).click();
    await selectOption(page, page, "搜索知识库", libraryName);
    await selectOption(page, page, "搜索文件类型", "MD");
    await until(async () => (await page.locator(".search-filter-count").innerText()) === "2", "active filter count");
    await page.getByRole("button", { name: /高级筛选/ }).click();
    await page.getByRole("combobox", { name: "搜索文件类型", exact: true }).waitFor({ state: "hidden" });
    await page.getByRole("region", { name: "资料搜索", exact: true }).getByRole("button", { name: "清除筛选条件", exact: true }).click();
    await until(async () => (await page.locator(".search-filter-count").count()) === 0, "filter clear");
    await page.getByRole("button", { name: /最近搜索与收藏/ }).click();
    await page.getByRole("button", { name: `再次搜索：${title}`, exact: true }).first().waitFor();
    await page.getByRole("button", { name: /最近搜索与收藏/ }).click();
    passed("搜索首屏收起高级筛选及历史，启用两项显示计数与摘要，清除后恢复默认范围");

    await page.locator(".search-result").getByRole("button", { name: title, exact: true }).click();
    const reader = page.getByRole("dialog", { name: "阅读资料", exact: true });
    await reader.getByRole("heading", { name: "原件预览正文", exact: true }).waitFor();
    assert.equal(await reader.getByRole("radio", { name: "源文件", exact: true }).isChecked(), true);
    assert.equal(await reader.getByRole("button", { name: "资料信息", exact: true }).getAttribute("aria-expanded"), "false");
    assert.equal(await reader.getByRole("button", { name: "更多操作", exact: true }).getAttribute("aria-expanded"), "false");
    assert.equal(await reader.getByRole("button", { name: "内容版本", exact: true }).isVisible(), false);
    assert.equal(await reader.getByRole("button", { name: "下载原文件", exact: true }).isVisible(), true);
    await reader.getByRole("button", { name: "资料信息", exact: true }).click();
    await reader.getByRole("heading", { name: "资料信息与有效期", exact: true }).waitFor();
    await reader.getByRole("button", { name: "更多操作", exact: true }).click();
    await reader.getByRole("button", { name: "内容版本", exact: true }).waitFor();
    assert.equal(await reader.getByRole("heading", { name: "资料信息与有效期", exact: true }).count(), 0);
    await reader.getByRole("button", { name: "更多操作", exact: true }).click();
    await closeReader(page);
    passed("资料默认显示Markdown原件排版，信息和管理默认收起，下载始终可达且不同面板互斥");

    const current = await get(editor, `/api/documents/${doc}`);
    const revisionResponse = await editor.context.post(`/api/documents/${doc}/versions`, { headers: editor.headers, multipart: {
      currentVersion: String(current.version), note: "通知深链修订", file: { name: "修订.txt", mimeType: "text/plain", buffer: Buffer.from("新修订正文") },
    } });
    assert.equal(revisionResponse.status(), 200);
    const revision = (await revisionResponse.json()).number;
    await change(editor, "post", `/api/documents/${doc}/versions/${revision}/transition`, { action: "submit", version: 0 });
    await notificationButton(page).click();
    await notification.getByRole("button", { name: "刷新通知", exact: true }).click();
    const revisionNotice = notification.locator("li").filter({ hasText: title });
    await revisionNotice.getByRole("button", { name: /^查\s*看$/ }).click();
    const revisionModal = page.getByRole("dialog", { name: `审阅修订 V${revision}`, exact: true });
    await revisionModal.waitFor();
    await revisionModal.locator(".ant-modal-close").click();
    await closeReader(page);
    passed("从通知直达指定修订，管理面板折叠仍可自动打开版本审核，保留深链能力");

    await page.locator(".nav-secondary > summary").click();
    await page.getByRole("button", { name: "知识库管理", exact: true }).click();
    const libraryRow = page.getByRole("row").filter({ has: page.getByText(libraryName, { exact: true }) });
    await libraryRow.getByRole("button", { name: "成员权限", exact: true }).click();
    let permissionsModal = page.getByRole("dialog", { name: `成员权限 · ${libraryName}`, exact: true });
    await permissionsModal.locator(".ant-list-item").filter({ hasText: editorName }).getByRole("button", { name: /^编\s*辑$/ }).click();
    for (const label of ["阅读", "编辑", "审核", "直接发布", "下载"]) await permissionsModal.getByRole("checkbox", { name: label, exact: true }).check();
    await permissionsModal.getByRole("button", { name: "保存授权", exact: true }).click();
    await until(async () => {
      const value = (await get(owner, `/api/libraries/${library}/members`)).find(item => item.userId === editorId);
      return ["READ", "EDIT", "REVIEW", "PUBLISH", "DOWNLOAD"].every(key => value.permissions.includes(key));
    }, "multiple permissions saved");
    passed("同一成员从权限字典同时获得编辑、审核、直接发布和下载，服务端返回各独立权限");

    await permissionsModal.getByRole("checkbox", { name: "下载", exact: true }).uncheck();
    const alternateRow = permissionsModal.locator(".ant-list-item").filter({ hasText: alternateName });
    await alternateRow.getByRole("button", { name: /^编\s*辑$/ }).click();
    const switchConfirm = page.getByRole("dialog", { name: "放弃当前成员未保存的权限修改？", exact: true });
    await switchConfirm.getByRole("button", { name: "继续编辑", exact: true }).click();
    assert.ok((await permissionsModal.locator(".ant-select-selection-item").innerText()).includes(editorName));
    assert.equal(await permissionsModal.getByRole("checkbox", { name: "下载", exact: true }).isChecked(), false);
    await alternateRow.getByRole("button", { name: /^编\s*辑$/ }).click();
    await switchConfirm.getByRole("button", { name: "放弃并切换", exact: true }).click();
    assert.ok((await permissionsModal.locator(".ant-select-selection-item").innerText()).includes(alternateName));
    assert.equal(await permissionsModal.getByRole("checkbox", { name: "编辑", exact: true }).isChecked(), false);
    await permissionsModal.locator(".ant-list-item").filter({ hasText: editorName }).getByRole("button", { name: /^编\s*辑$/ }).click();
    assert.equal(await permissionsModal.getByRole("checkbox", { name: "下载", exact: true }).isChecked(), true);
    passed("切换成员前保护未保存权限，取消切换保留原成员草稿，确认后载入目标成员当前授权");
    await permissionsModal.getByRole("checkbox", { name: "下载", exact: true }).uncheck();
    await permissionsModal.locator(".ant-modal-close").click();
    const draftConfirm = page.getByRole("dialog", { name: "放弃未保存的权限修改？", exact: true });
    await draftConfirm.getByRole("button", { name: "继续编辑", exact: true }).click();
    assert.equal(await permissionsModal.getByRole("checkbox", { name: "下载", exact: true }).isChecked(), false);
    await permissionsModal.locator(".ant-modal-close").click();
    await draftConfirm.getByRole("button", { name: "放弃修改", exact: true }).click();
    await permissionsModal.waitFor({ state: "hidden" });
    assert.ok((await get(owner, `/api/libraries/${library}/members`)).find(item => item.userId === editorId).permissions.includes("DOWNLOAD"));
    passed("取消权限编辑保护未保存草稿，继续编辑保留勾选，放弃后服务端授权保持已保存值");

    const dictionary = await get(owner, "/api/library-permissions");
    assert.deepEqual(dictionary.permissions.map(item => item.key).sort(), ["READ", "EDIT", "REVIEW", "PUBLISH", "DOWNLOAD", "MANAGE"].sort());
    const selfReview = await editor.context.post(`/api/documents/${pending}/transition`, { headers: editor.headers, data: { action: "approve", version: (await get(editor, `/api/documents/${pending}`)).version } });
    assert.equal(selfReview.status(), 403);
    const ownBeforeMode = await createDocument(editor, library, "发布策略验证草稿", "直接发布需要明确的库策略和独立权限");
    const forbiddenPublish = await editor.context.post(`/api/documents/${ownBeforeMode}/transition`, { headers: editor.headers, data: { action: "publish", version: 0 } });
    assert.equal(forbiddenPublish.status(), 403);
    const otherDoc = await createDocument(owner, library, "交叉审核验证资料", "具有编辑及审核权限的成员可审核其他作者资料");
    await move(owner, otherDoc, "submit");
    await move(editor, otherDoc, "approve");
    assert.equal((await get(owner, `/api/documents/${otherDoc}`)).status, "PUBLISHED");
    passed("权限可组合且禁止自审，独立审核库拒绝直接发布，编辑兼审核成员可审核他人资料");

    await libraryRow.getByRole("button", { name: "发布流程", exact: true }).click();
    const flow = page.getByRole("dialog", { name: `发布流程 · ${libraryName}`, exact: true });
    await selectOption(page, flow, "发布流程", "授权直接发布：作者需同时有编辑与发布权限");
    const beforeConflict = (await get(owner, "/api/libraries/manageable")).find(item => item.id === library);
    await change(owner, "put", `/api/libraries/${library}/publish-mode`, { mode: "INDEPENDENT_REVIEW", version: beforeConflict.version });
    await flow.getByRole("button", { name: "保存流程", exact: true }).click();
    await page.getByText("发布流程已由他人修改，已加载最新设置，请确认后重新保存。", { exact: true }).waitFor();
    assert.equal(await flow.isVisible(), true);
    assert.ok((await flow.locator(".ant-select-selection-item").innerText()).includes("独立审核"));
    await selectOption(page, flow, "发布流程", "授权直接发布：作者需同时有编辑与发布权限");
    await flow.getByRole("button", { name: "保存流程", exact: true }).click();
    await flow.waitFor({ state: "hidden" });
    assert.equal((await get(owner, "/api/libraries/manageable")).find(item => item.id === library).publishMode, "DIRECT_PUBLISH");
    passed("发布流程发生409版本冲突时保留窗口并载入服务器最新配置，确认后可再次保存");
    const authorPage = await page.context().browser().newPage({ viewport: { width: 1440, height: 1000 } });
    extraPages.push(authorPage); authorPage.on("pageerror", error => errors.push(error.message));
    await signIn(authorPage, editorName);
    await authorPage.getByRole("button", { name: "知识库", exact: true }).click();
    await authorPage.getByRole("button", { name: new RegExp(libraryName) }).click();
    await authorPage.getByRole("button", { name: "发布策略验证草稿", exact: true }).click();
    await authorPage.getByRole("button", { name: "发布资料", exact: true }).click();
    await until(async () => (await get(editor, `/api/documents/${ownBeforeMode}`)).status === "PUBLISHED", "direct publish completed");
    await closeReader(authorPage);
    passed("负责人在页面启用授权直接发布后，具备编辑及发布权限的作者可从资料页发布自己的草稿");

    const revokeTitle = "审核通知撤权验证资料";
    const revokeDoc = await createDocument(owner, library, revokeTitle, "撤销审核权限后不得保留可处理通知");
    await move(owner, revokeDoc, "submit");
    const reviewerSignal = (await get(editor, "/api/workspace/signals")).items.find(item => item.documentId === revokeDoc);
    assert.ok(reviewerSignal);
    await notificationButton(authorPage).click();
    const authorInbox = authorPage.getByRole("dialog", { name: "通知", exact: true });
    await authorInbox.getByRole("button", { name: "刷新通知", exact: true }).click();
    await authorInbox.getByText(revokeTitle, { exact: true }).waitFor();
    await change(owner, "put", `/api/libraries/${library}/member-permissions`, { userId: editorId, permissions: ["READ", "EDIT", "PUBLISH", "DOWNLOAD"] });
    await authorInbox.getByRole("button", { name: "刷新通知", exact: true }).click();
    await authorInbox.getByText(revokeTitle, { exact: true }).waitFor({ state: "hidden" });
    assert.ok(!(await get(editor, "/api/workspace/signals")).items.some(item => item.key === reviewerSignal.key));
    assert.equal((await editor.context.post(`/api/workspace/notifications/${reviewerSignal.key}/read`, { headers: editor.headers })).status(), 404);
    await authorInbox.locator(".ant-drawer-close").click();
    passed("撤销审核权限后刷新通知移除旧审核事项，服务端拒绝继续操作历史通知标识");

    const unavailable = route => route.fulfill({ status: 503, contentType: "application/json", body: '{"message":"fixture unavailable"}' });
    await notificationButton(page).click();
    await page.route("**/api/workspace/signals", unavailable);
    await notification.getByRole("button", { name: "刷新通知", exact: true }).click();
    await notification.getByText("通知加载失败", { exact: true }).waitFor();
    assert.equal(await notification.locator(".workspace-notices li").count(), 0);
    await page.unroute("**/api/workspace/signals", unavailable);
    await notification.getByRole("button", { name: /^重\s*试$/ }).click();
    await notification.locator(".workspace-notices li").first().waitFor();
    await notification.locator(".ant-drawer-close").click();
    passed("通知接口故障隐藏旧通知内容并可重试恢复，避免展示已无法确认权限的缓存");

    const privateLibrary = (await (await change(editor, "post", "/api/libraries", { name: "非成员管理边界验证库", description: "管理与内容权限分别授权" })).json()).id;
    const privateDoc = await createDocument(editor, privateLibrary, "非成员资料", "管理员尚未获内容访问授权");
    assert.equal((await owner.context.get(`/api/documents/${privateDoc}`)).status(), 404);
    assert.ok(!(await get(owner, "/api/libraries")).some(item => item.id === privateLibrary));
    assert.ok((await get(owner, "/api/libraries/manageable")).find(item => item.id === privateLibrary).permissions.includes("MANAGE"));
    await page.reload(); await page.locator(".nav-secondary > summary").click();
    await page.getByRole("button", { name: "知识库管理", exact: true }).click();
    const privateRow = page.getByRole("row").filter({ has: page.getByText("非成员管理边界验证库", { exact: true }) });
    await privateRow.getByRole("button", { name: "成员权限", exact: true }).click();
    const privateModal = page.getByRole("dialog", { name: "成员权限 · 非成员管理边界验证库", exact: true });
    await privateModal.getByText(editorName, { exact: false }).first().waitFor();
    await privateModal.locator(".ant-modal-close").click();
    passed("系统管理员可管理自己未加入的知识库及成员授权，未经阅读授权仍不能越权读取资料");

    const recipient = "qa_experience_reader";
    await change(owner, "post", "/api/admin/users", { username: recipient, displayName: "通知验收成员", password });
    const recipientId = (await get(owner, "/api/admin/users")).find(item => item.username === recipient).id;
    await change(owner, "put", `/api/libraries/${library}/member-permissions`, { userId: recipientId, permissions: ["READ"] });
    const commentText = "通知定位与撤权验证正文";
    await change(owner, "post", `/api/documents/${doc}/comments`, { body: commentText, mentions: [recipient] });
    const recipientApi = await login(recipient, password);
    const mentionSignal = (await get(recipientApi, "/api/workspace/signals")).items.find(item => item.kind === "MENTION");
    assert.ok(mentionSignal); assert.equal(mentionSignal.documentId, null); assert.ok(!JSON.stringify(mentionSignal).includes(title));
    const receiver = await page.context().browser().newPage({ viewport: { width: 390, height: 844 } });
    extraPages.push(receiver); receiver.on("pageerror", error => errors.push(error.message));
    await signIn(receiver, recipient);
    await notificationButton(receiver).click();
    const receiverInbox = receiver.getByRole("dialog", { name: "通知", exact: true });
    await receiverInbox.getByRole("button", { name: /^查\s*看$/ }).click();
    const commentModal = receiver.getByRole("dialog", { name: "资料评论", exact: true });
    await commentModal.locator(".comment-card-highlight").getByText(commentText, { exact: true }).waitFor();
    await until(async () => (await get(recipientApi, "/api/workspace/signals")).items.find(item => item.key === mentionSignal.key)?.read === true, "mention read");
    await change(owner, "delete", `/api/libraries/${library}/members/${recipientId}`);
    await commentModal.waitFor({ state: "hidden", timeout: 15000 });
    assert.equal((await recipientApi.context.get(`/api/documents/${doc}`)).status(), 404);
    assert.equal((await recipientApi.context.get(`/api/comment-mentions/${mentionSignal.mentionId}/target`)).status(), 404);
    assert.ok(!(await receiver.locator("body").innerText()).includes(commentText));
    assert.ok(!(await receiver.locator("body").innerText()).includes(title));
    passed("评论通知不泄露资料标题，390px通知可定位评论，撤权后关闭资料及讨论并拒绝历史跳转");

    await change(owner, "put", `/api/libraries/${library}/member-permissions`, { userId: alternateId, permissions: ["READ", "MANAGE"] });
    const managerApi = await login(alternateName, password);
    const managerPage = await page.context().browser().newPage({ viewport: { width: 1440, height: 1000 } });
    extraPages.push(managerPage); managerPage.on("pageerror", error => errors.push(error.message));
    await signIn(managerPage, alternateName);
    await managerPage.locator(".nav-secondary > summary").click();
    await managerPage.getByRole("button", { name: "知识库管理", exact: true }).click();
    const managedRow = managerPage.getByRole("row").filter({ has: managerPage.getByText(libraryName, { exact: true }) });
    await managedRow.getByRole("button", { name: "成员权限", exact: true }).click();
    const managedPermissions = managerPage.getByRole("dialog", { name: `成员权限 · ${libraryName}`, exact: true });
    await managedPermissions.waitFor();
    await change(owner, "put", `/api/libraries/${library}/member-permissions`, { userId: alternateId, permissions: ["READ"] });
    await managedPermissions.waitFor({ state: "hidden", timeout: 15000 });
    await managedRow.waitFor({ state: "hidden", timeout: 15000 });
    assert.equal((await managerApi.context.get(`/api/libraries/${library}/members`)).status(), 403);
    passed("普通成员管理权限撤销后自动关闭授权窗口并隐藏管理列表旧数据，后端拒绝成员管理接口");

    await page.getByRole("button", { name: "工作台", exact: true }).click();
    await setTheme(page, "深色", "dark", "dark");
    await until(async () => (await page.locator(".ant-message-notice").count()) === 0, "messages settled");
    await page.screenshot({ path: path.join(root, "docs/evidence/workspace-experience-desktop-dark.png"), fullPage: true, animations: "disabled" });
    await page.setViewportSize({ width: 390, height: 844 });
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    await page.screenshot({ path: path.join(root, "docs/evidence/workspace-experience-mobile-dark.png"), fullPage: true, animations: "disabled" });
    const mobileSidebar = await page.locator(".sidebar").boundingBox();
    await page.getByRole("button", { name: "管理与更多", exact: true }).click();
    await page.getByRole("menuitem", { name: "知识库管理", exact: true }).click();
    await page.getByRole("heading", { name: "知识库管理", exact: true }).waitFor();
    assert.equal(await page.locator(".nav-secondary").isVisible(), false);
    const managedSidebar = await page.locator(".sidebar").boundingBox();
    console.log("mobile-sidebar-geometry", JSON.stringify({ before: mobileSidebar, after: managedSidebar }));
    assert.ok(mobileSidebar && managedSidebar && managedSidebar.height <= mobileSidebar.height + 2 && managedSidebar.height < 160);
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    passed("390px管理菜单使用独立入口，进入管理页后导航保持单行收纳，不大幅挤占页面高度");
    await setTheme(page, "浅色", "light", "light");
    await page.getByRole("navigation", { name: "主导航", exact: true }).getByRole("button", { name: "搜索资料", exact: true }).click();
    await page.getByLabel("搜索关键词", { exact: true }).fill(title);
    await page.getByRole("region", { name: "资料搜索", exact: true }).getByRole("button", { name: "搜索", exact: true }).click();
    await page.locator(".search-result").getByRole("button", { name: title, exact: true }).click();
    await page.getByRole("heading", { name: "原件预览正文", exact: true }).waitFor();
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    await page.screenshot({ path: path.join(root, "docs/evidence/workspace-experience-mobile-reader.png"), fullPage: true, animations: "disabled" });
    await closeReader(page);
    assert.deepEqual(errors, []);
    passed("桌面深色、390px深色工作台及浅色资料原件均生成截图，窄屏无横向溢出且无浏览器运行错误");
    report("workspace-experience", { viewportChecks: ["1440x1000 dark dashboard", "390x844 dark dashboard", "390x844 light reader"] });
  } catch (error) {
    const diagnostic = await page.locator('[role="dialog"]').evaluateAll(items => items.map(item => ({
      attributes: Object.fromEntries([...item.attributes].map(attribute => [attribute.name, attribute.value])),
      labelledBy: item.getAttribute("aria-labelledby"), label: item.getAttribute("aria-label"),
      title: document.getElementById(item.getAttribute("aria-labelledby"))?.textContent,
      ancestors: (() => { const result = []; for (let element = item; element; element = element.parentElement) result.push({ tag: element.tagName, class: element.getAttribute("class"), hidden: element.getAttribute("aria-hidden"), inert: element.inert }); return result; })(),
      buttons: [...item.querySelectorAll("button")].map(button => ({ text: button.textContent, disabled: button.disabled, ariaLabel: button.getAttribute("aria-label") })),
    })));
    const geometry = await page.evaluate(() => ({
      viewport: { width: innerWidth, height: innerHeight }, scrollWidth: document.documentElement.scrollWidth,
      overflow: [...document.querySelectorAll("*")].filter(element => {
        const rect = element.getBoundingClientRect(), style = getComputedStyle(element);
        return rect.width > 0 && (rect.right > innerWidth + 1 || rect.left < -1) && style.visibility !== "hidden" && style.display !== "none";
      }).map(element => {
        const rect = element.getBoundingClientRect(), style = getComputedStyle(element);
        return { tag: element.tagName, class: element.getAttribute("class"), text: element.textContent?.slice(0, 100),
          rect: { x: rect.x, y: rect.y, width: rect.width, height: rect.height, right: rect.right },
          position: style.position, overflowX: style.overflowX, display: style.display, visibility: style.visibility };
      }),
    }));
    fs.writeFileSync(path.join(root, ".local/workspace-dom-diagnostic.json"), JSON.stringify({ dialogs: diagnostic, geometry, accessibility: await page.locator("body").ariaSnapshot() }, null, 2));
    console.log("workspace dialog diagnostics saved");
    throw error;
  } finally {
    for (const extraPage of extraPages) await extraPage.close();
  }
}
run(main, "workspace-experience");
