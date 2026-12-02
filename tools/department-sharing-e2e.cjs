const { path, root, assert, setup, openUi, upload, get, change, passed, report, run } =
  require("./governance-e2e-support.cjs");

async function main() {
  const { owner, editor, editorId, editorName, library } = await setup("department_share");
  const libraryName = (await get(owner, "/api/libraries")).find(item => item.id === library).name;
  const term = "departmentpolicyfixture";
  const document = await upload(editor, owner, library, term);
  const source = "/api/documents/" + document;
  const shares = "/api/libraries/" + library + "/department-shares";
  await change(owner, "delete", "/api/libraries/" + library + "/members/" + editorId);

  const teamName = "研发交付部";
  await change(owner, "post", "/api/admin/departments", { code: "team-share", name: teamName });
  const team = (await get(owner, "/api/admin/departments")).find(item => item.code === "team-share");
  await change(owner, "post", "/api/admin/departments",
    { code: "team-child", name: "下属小组", parentId: team.id });
  const child = (await get(owner, "/api/admin/departments")).find(item => item.code === "team-child");
  const move = (departmentId, version) =>
    change(owner, "put", "/api/admin/users/" + editorId, { displayName: editorName, departmentId, version });
  await move(team.id, 0);
  assert.equal((await editor.context.get(source)).status(), 404);
  assert.ok([403, 404].includes((await editor.context.get(shares)).status()));
  passed("未共享时同企业员工看不到知识库资料，也无法读取授权管理页");

  const page = await openUi();
  await page.getByRole("button", { name: "知识库", exact: true }).click();
  await page.getByRole("button", { name: new RegExp(libraryName) }).click();
  await page.getByRole("button", { name: "部门共享", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "知识库部门共享" });
  const select = async (label, option) => {
    const input = dialog.getByRole("combobox", { name: label, exact: true });
    await input.focus();
    await input.press("ArrowDown");
    await page.locator(".ant-select-dropdown:visible .ant-select-item-option").filter({ hasText: option }).click();
  };
  await dialog.getByRole("button", { name: "添加部门", exact: true }).click();
  await select("共享部门", teamName);
  await dialog.getByRole("button", { name: "保存共享", exact: true }).click();
  await dialog.getByText("禁止下载", { exact: true }).waitFor();
  const shared = (await get(editor, "/api/libraries")).find(item => item.id === library);
  assert.equal(shared.memberRole, "READER");
  assert.equal(shared.canDownload, false);
  assert.equal((await get(editor, source)).title, term);
  assert.equal((await get(editor, "/api/search/fulltext?mode=exact&libraryId=" + library + "&q=" + term)).items[0].id, document);
  const download = () => editor.context.post(source + "/download", { headers: editor.headers });
  assert.equal((await download()).status(), 403);
  assert.ok([403, 404].includes((await editor.context.get(shares)).status()));
  passed("网页新增部门读者授权后，直属员工可查阅，默认禁止下载");

  await dialog.getByRole("button", { name: /^编\s*辑$/ }).click();
  await select("部门权限预设", "阅读与编辑");
  await dialog.getByRole("checkbox", { name: "允许下载原件" }).check();
  await dialog.getByRole("button", { name: "保存共享", exact: true }).click();
  await dialog.getByText("允许下载", { exact: true }).waitFor();
  assert.equal((await get(editor, "/api/libraries")).find(item => item.id === library).memberRole, "EDITOR");
  assert.equal((await download()).status(), 200);
  await change(owner, "put", "/api/libraries/" + library + "/members",
    { userId: editorId, role: "READER", canDownload: false });
  const rows = (await get(editor, "/api/libraries")).filter(item => item.id === library);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].memberRole, "READER");
  assert.equal((await download()).status(), 403);
  await change(owner, "delete", "/api/libraries/" + library + "/members/" + editorId);
  passed("编辑共享和下载生效，个人读者授权优先且库列表无重复");

  await move(child.id, 1);
  assert.equal((await editor.context.get(source)).status(), 404);
  assert.equal((await download()).status(), 404);
  assert.equal((await editor.context.get("/api/search/fulltext?q=" + term + "&libraryId=" + library)).status(), 404);
  await move(team.id, 2);
  assert.equal((await editor.context.get(source)).status(), 200);
  passed("调岗后原有会话无法通过历史地址访问，子部门不继承");

  await page.screenshot({ path: path.join(root, "docs/evidence/department-sharing-desktop.png"), animations: "disabled" });
  await page.setViewportSize({ width: 390, height: 844 });
  const dialogBox = await dialog.boundingBox();
  assert.ok(dialogBox && dialogBox.x >= 0 && dialogBox.x + dialogBox.width <= 390);
  await page.screenshot({ path: path.join(root, "docs/evidence/department-sharing-mobile.png"), animations: "disabled" });
  await dialog.getByRole("button", { name: /^撤\s*销$/ }).click();
  await page.locator(".ant-popover:visible").getByRole("button", { name: /^撤\s*销$/ }).click();
  await dialog.getByText("尚未共享给部门").waitFor();
  assert.equal((await editor.context.get(source)).status(), 404);
  assert.equal((await get(editor, "/api/libraries")).length, 0);
  passed("390px界面可撤销授权，原有会话随即失去库和资料权限");
  report("department-sharing");
}

run(main, "department-sharing");
