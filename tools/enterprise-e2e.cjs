const { chromium, request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs');
const path = require('path');
const assert = require('assert/strict');
const crypto = require('crypto');

const root = path.resolve(__dirname, '..');
const configuration = Object.fromEntries(fs.readFileSync(path.join(root, '.local/e2e.properties'), 'utf8')
  .split(/\r?\n/).filter(line => line.includes('=')).map(line => {
    const position = line.indexOf('=');
    return [line.slice(0, position), line.slice(position + 1)];
  }));
const bootstrapPassword = configuration['knowledge.bootstrap.password'];
const password = 'Qa1!' + crypto.randomBytes(20).toString('base64url');
const temporaryPassword = 'Temporary-Enterprise-2026!';
const personalPassword = 'Personal-Enterprise-2026!';
const secrets = [bootstrapPassword, password, temporaryPassword, personalPassword];
const suffix = Date.now().toString(36);
const readerName = 'qa_member_' + suffix;
const writerName = 'qa_writer_' + suffix;
const clients = [];
const checks = [];
let browser;
let activePage;
const evidence = path.join(root, 'docs/evidence');

function passed(name) { checks.push({ name, result: 'passed' }); }
async function client(username, secret) {
  const context = await request.newContext({ baseURL: 'http://127.0.0.1:8081' });
  clients.push(context);
  let csrf = await (await context.get('/api/auth/csrf')).json();
  const login = await context.post('/api/auth/login', { form: { username, password: secret }, headers: { [csrf.headerName]: csrf.token } });
  assert.equal(login.status(), 200, 'API login failed');
  csrf = await (await context.get('/api/auth/csrf')).json();
  return { context, headers: { [csrf.headerName]: csrf.token } };
}
async function mutate(actor, method, url, data) {
  return actor.context[method](url, { data, headers: actor.headers });
}
async function login(page, username, secret) {
  await page.goto('http://127.0.0.1:5174');
  await page.getByLabel('账号', { exact: true }).fill(username);
  await page.getByLabel('密码', { exact: true }).fill(secret);
  await page.getByRole('button', { name: /^登\s*录$/ }).click();
}
async function confirm(page) {
  await page.locator('.ant-popover:visible').getByRole('button', { name: /^确\s*[定认]$/ }).click();
}
async function libraryMenu(page, name) {
  await page.getByRole('button', { name: '知识库设置', exact: true }).click();
  await page.getByRole('menuitem', { name, exact: true }).click();
}
async function until(check, label) {
  for (let attempt = 0; attempt < 60; attempt++) {
    if (await check()) return;
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  throw new Error('Timed out waiting for ' + label);
}

async function main() {
  fs.mkdirSync(evidence, { recursive: true });
  const admin = await client('admin', bootstrapPassword);
  browser = await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  const context = await browser.newContext({ viewport: { width: 1440, height: 960 } });
  const page = await context.newPage();
  activePage = page;
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await login(page, 'admin', bootstrapPassword);
  await page.getByRole('heading', { name: '你好，系统管理员' }).waitFor();

  await page.getByRole('button', { name: '组织架构', exact: true }).click();
  await page.getByRole('button', { name: '新建部门', exact: true }).click();
  let dialog = page.getByRole('dialog', { name: '新建部门', exact: true });
  await dialog.getByLabel('部门名称').fill('研发中心');
  await dialog.getByLabel('部门编码').fill('RND');
  await dialog.getByRole('button', { name: '保存部门', exact: true }).click();
  await page.getByRole('row').filter({ hasText: 'RND' }).waitFor();
  const departments = await (await admin.context.get('/api/admin/departments')).json();
  const department = departments.find(item => item.code === 'RND');
  assert.ok(department);
  passed('组织页面新建部门并保存到MySQL');

  await page.getByRole('button', { name: '账号管理', exact: true }).click();
  await page.getByRole('button', { name: '创建账号', exact: true }).click();
  dialog = page.getByRole('dialog', { name: '创建企业账号', exact: true });
  await dialog.getByLabel('姓名', { exact: true }).fill('部门成员');
  await dialog.getByLabel('账号', { exact: true }).fill(readerName);
  await dialog.getByLabel('初始密码', { exact: true }).fill(password);
  await dialog.getByLabel('所属部门', { exact: true }).click();
  await page.locator('.ant-select-dropdown:visible').getByText('研发中心', { exact: true }).click();
  await dialog.getByRole('button', { name: '保存账号', exact: true }).click();
  await page.getByRole('row').filter({ hasText: readerName }).waitFor();
  assert.equal((await mutate(admin, 'post', '/api/admin/users', { username: writerName, displayName: '研发编辑', password, departmentId: department.id })).status(), 200);
  const users = await (await admin.context.get('/api/admin/users')).json();
  const member = users.find(user => user.username === readerName);
  const writerUser = users.find(user => user.username === writerName);
  assert.equal(member.departmentId, department.id);
  passed('账号页面创建成员并分配部门');
  const reader = await client(readerName, password);
  const writer = await client(writerName, password);

  await page.getByRole('button', { name: '知识库', exact: true }).click();
  await page.getByRole('button', { name: '新建知识库', exact: true }).click();
  dialog = page.getByRole('dialog', { name: '新建知识库', exact: true });
  await dialog.getByLabel('知识库名称').fill('研发协作知识库');
  await dialog.getByLabel('用途说明').fill('团队研发规范与协作经验，按成员和文档授权共享。');
  await dialog.getByRole('button', { name: '创建知识库', exact: true }).click();
  await page.getByRole('heading', { level: 1, name: '研发协作知识库', exact: true }).waitFor();
  const getLibrary = async () => (await (await admin.context.get('/api/libraries')).json()).find(item => item.name === '研发协作知识库');
  const library = await getLibrary();
  const ownerId = (await (await admin.context.get('/api/auth/me')).json()).id;
  await page.getByRole('button',{name:'管理成员',exact:true}).click();
  dialog=page.getByRole('dialog',{name:'知识库成员',exact:true});
  await dialog.getByRole('combobox',{name:'企业成员',exact:true}).fill(writerName);
  await page.locator('.ant-select-dropdown:visible').getByText(`研发编辑 / ${writerName}`,{exact:true}).click();
  await dialog.getByRole('combobox',{name:'访问角色',exact:true}).press('ArrowDown');
  await page.locator('.ant-select-dropdown:visible').getByText('编辑',{exact:true}).click();
  await dialog.getByRole('button',{name:'保存授权',exact:true}).click();
  await until(async()=> (await (await admin.context.get(`/api/libraries/${library.id}/members`)).json()).some(person=>person.userId===writerUser.id&&person.memberRole==='EDITOR'),'member assignment');
  await dialog.locator('.ant-modal-close').click();
  assert.equal((await mutate(admin, 'put', `/api/libraries/${library.id}/members`, { userId: member.id, role: 'READER' })).status(), 200);
  passed('界面按账号搜索成员并授予编辑角色');

  await libraryMenu(page, '名称与容量');
  dialog = page.getByRole('dialog', { name: '名称与容量', exact: true });
  await dialog.getByLabel('容量配额（MiB）').fill('2');
  await dialog.getByRole('button', { name: '保存设置', exact: true }).click();
  await until(async () => (await getLibrary()).quotaBytes === 2 * 1048576, 'quota');
  passed('界面配置知识库容量并落库');

  const source = Buffer.from('# 研发协作规范\n\n代码合并前完成独立评审。\n重要设计保留来源和修订记录。', 'utf8');
  const upload = await writer.context.post(`/api/libraries/${library.id}/documents`, { multipart: { file: { name: '研发协作规范.md', mimeType: 'text/markdown', buffer: source } }, headers: writer.headers });
  assert.equal(upload.status(), 200);
  const documentId = (await upload.json()).id;
  assert.equal((await mutate(writer, 'post', `/api/documents/${documentId}/transition`, { action: 'submit', version: 0 })).status(), 200);
  await page.reload();
  await page.getByRole('button', { name: '知识库', exact: true }).click();
  await page.getByRole('button', { name: /研发协作知识库/ }).click();
  await page.getByRole('button', { name: '研发协作规范', exact: true }).click();
  await page.getByRole('button', { name: '批准发布', exact: true }).click();
  await page.locator('.reader-heading').getByText('已发布', { exact: true }).waitFor();

  await page.getByRole('button', { name: '文档权限', exact: true }).click();
  dialog = page.getByRole('dialog', { name: '文档访问范围', exact: true });
  await dialog.getByRole('switch', { name: '仅指定成员可访问', exact: true }).click();
  await dialog.getByRole('combobox', {name:'可访问成员',exact:true}).click();
  await page.locator('.ant-select-dropdown:visible').getByText('系统管理员 / admin', { exact: true }).click();
  await page.locator('.ant-select-dropdown:visible').getByText(`部门成员 / ${readerName}`, { exact: true }).click();
  await dialog.locator('.ant-modal-title').click();
  await page.screenshot({ path: path.join(evidence, 'document-access.png'), fullPage: true });
  await dialog.getByRole('button', { name: '保存文档权限', exact: true }).click();
  await page.locator('.reader-heading').getByText('仅指定成员', { exact: true }).waitFor();
  assert.equal((await writer.context.get(`/api/documents/${documentId}`)).status(), 404);
  assert.equal((await reader.context.get(`/api/documents/${documentId}`)).status(), 200);
  passed('界面设置文档白名单，编辑身份不能绕过限制');

  assert.equal((await mutate(reader, 'post', `/api/documents/${documentId}/download`)).status(), 403);
  assert.equal((await mutate(admin, 'put', `/api/libraries/${library.id}/members`, { userId: member.id, role: 'READER', canDownload: true })).status(), 200);
  const original = await mutate(reader, 'post', `/api/documents/${documentId}/download`);
  assert.equal(original.status(), 200);
  assert.deepEqual(await original.body(), source);
  const downloadPromise = page.waitForEvent('download');
  await page.getByRole('button', { name: '下载原文件', exact: true }).click();
  assert.equal((await downloadPromise).suggestedFilename(), '研发协作规范.md');
  passed('下载权限独立校验，原始字节和中文文件名完整');
  await page.locator('.ant-drawer-close').click();

  await libraryMenu(page, '归档为只读');
  await page.getByRole('dialog').getByRole('button', { name: /^确\s*认$/ }).click();
  await page.getByText('已归档，只读', { exact: true }).waitFor();
  assert.equal(await page.getByRole('button', { name: '导入资料', exact: true }).count(), 0);
  assert.equal((await reader.context.get(`/api/documents/${documentId}`)).status(), 200);
  await page.getByRole('button',{name:'研发协作规范',exact:true}).click();
  await page.getByRole('button',{name:'文档权限',exact:true}).waitFor();
  await page.locator('.ant-drawer-close').click();
  await libraryMenu(page, '恢复活动状态');
  await page.getByRole('dialog').getByRole('button', { name: /^确\s*认$/ }).click();
  await page.getByRole('button', { name: '导入资料', exact: true }).waitFor();
  passed('归档保持授权阅读并冻结内容写入，可恢复活动状态');

  await page.getByRole('button', { name: '研发协作规范', exact: true }).click();
  await page.getByRole('button', { name: '移入回收站', exact: true }).click();
  await confirm(page);
  await until(async () => (await reader.context.get(`/api/documents/${documentId}`)).status() === 404, 'document recycle');
  await libraryMenu(page, '资料回收站');
  dialog = page.getByRole('dialog', { name: '资料回收站', exact: true });
  await dialog.getByRole('button', { name: '恢复资料', exact: true }).click();
  await until(async () => (await reader.context.get(`/api/documents/${documentId}`)).status() === 200, 'document restore');
  await dialog.locator('.ant-modal-close').click();
  assert.equal((await writer.context.get(`/api/documents/${documentId}`)).status(), 404);
  passed('资料回收及恢复保留文档单独授权');

  await libraryMenu(page, '删除知识库');
  await page.getByRole('dialog').getByRole('button', { name: /^确\s*认$/ }).click();
  await until(async () => (await reader.context.get(`/api/documents/${documentId}`)).status() === 404, 'library recycle');
  await page.getByRole('button', { name: '回收站', exact: true }).click();
  await page.getByRole('button', { name: '恢复知识库', exact: true }).click();
  await confirm(page);
  await until(async () => (await reader.context.get(`/api/documents/${documentId}`)).status() === 200, 'library restore');
  passed('知识库回收及恢复保留资料与成员授权');

  await page.getByRole('button', { name: '我的笔记', exact: true }).click();
  await page.getByRole('button', { name: '新建笔记', exact: true }).click();
  await page.getByLabel('笔记标题').fill('研发工作记录');
  await page.getByLabel('笔记正文').fill('第一轮自动保存');
  await page.getByText('修改已保存', { exact: true }).waitFor();
  const getNote = async () => (await (await admin.context.get('/api/notes')).json()).find(note => note.title === '研发工作记录');
  let note = await getNote();
  assert.equal(note.content, '第一轮自动保存');
  await page.getByLabel('笔记正文').fill('第二轮自动保存');
  await page.getByText('修改已保存', { exact: true }).waitFor();
  passed('笔记停止输入后自动保存到MySQL');
  await page.getByRole('button', { name: '历史版本', exact: true }).click();
  let revision = page.locator('.ant-drawer .ant-list-item').filter({ has: page.getByText('版本 1', { exact: true }) });
  await revision.getByRole('button', { name: /^预\s*览$/ }).click();
  await page.locator('.note-history-preview').getByText('第一轮自动保存', { exact: true }).waitFor();
  await page.screenshot({ path: path.join(evidence, 'note-history.png'), fullPage: true });
  await revision.getByRole('button', { name: '恢复此版本', exact: true }).click();
  await confirm(page);
  await until(async () => (await getNote()).version === 3, 'note restore');
  await page.locator('.ant-drawer-close').click();
  assert.equal(await page.getByLabel('笔记正文').inputValue(), '第一轮自动保存');
  passed('笔记历史可预览，恢复产生新的版本');

  note = await getNote();
  await page.route('**/api/notes/*', async route => {
    if (route.request().method() === 'PUT') await new Promise(resolve => setTimeout(resolve, 350));
    await route.continue();
  });
  const savingRequest = page.waitForRequest(req => req.method() === 'PUT' && req.url().endsWith('/api/notes/' + note.id));
  await page.getByLabel('笔记正文').fill('正在保存的内容');
  await savingRequest;
  await page.getByLabel('笔记正文').fill('保存期间新增内容');
  await page.getByText('修改已保存', { exact: true }).waitFor();
  assert.equal((await getNote()).content, '保存期间新增内容');
  await page.unroute('**/api/notes/*');
  passed('保存请求进行期间继续输入，最新内容完整保留');

  note = await getNote();
  assert.equal((await mutate(admin, 'put', `/api/notes/${note.id}`, { ...note, content: '其他窗口版本' })).status(), 200);
  await page.getByLabel('笔记正文').fill('本窗口待保存草稿');
  await page.getByRole('button', { name: '加载服务器版本', exact: true }).waitFor();
  assert.equal(await page.getByLabel('笔记正文').inputValue(), '本窗口待保存草稿');
  assert.equal((await getNote()).content, '其他窗口版本');
  await page.getByRole('button', { name: '加载服务器版本', exact: true }).click();
  await confirm(page);
  await until(async () => await page.getByLabel('笔记正文').inputValue() === '其他窗口版本', 'conflict resolution');
  assert.equal((await reader.context.get(`/api/notes/${note.id}/history`)).status(), 404);
  passed('跨窗口版本冲突保留本地草稿，历史记录按所有者隔离');

  await page.getByRole('button', { name: '账号管理', exact: true }).click();
  let memberRow = page.getByRole('row').filter({ hasText: readerName });
  await memberRow.getByRole('button', { name: '重置密码', exact: true }).click();
  dialog = page.getByRole('dialog', { name: '重置成员密码', exact: true });
  await dialog.getByLabel('临时密码', { exact: true }).fill(temporaryPassword);
  await dialog.getByRole('button', { name: '重置并下线', exact: true }).click();
  await page.getByRole('dialog', { name: '重置成员密码', exact: true }).waitFor({ state: 'hidden' });
  assert.equal((await reader.context.get('/api/auth/me')).status(), 401);
  passed('管理员界面重置密码撤销旧会话');

  const memberContext = await browser.newContext({ viewport: { width: 1280, height: 900 } });
  const memberPage = await memberContext.newPage();
  activePage = memberPage;
  memberPage.on('pageerror', error => errors.push(error.message));
  await login(memberPage, readerName, temporaryPassword);
  const forced = memberPage.getByRole('dialog', { name: '请设置你的新密码', exact: true });
  await forced.getByLabel('当前密码', { exact: true }).fill(temporaryPassword);
  await forced.getByLabel('新密码', { exact: true }).fill(personalPassword);
  await forced.getByLabel('确认新密码', { exact: true }).fill(personalPassword);
  await forced.getByRole('button', { name: '修改密码并重新登录', exact: true }).click();
  await memberPage.getByRole('heading', { name: '登录工作空间', exact: true }).waitFor();
  await login(memberPage, readerName, personalPassword);
  await memberPage.getByRole('heading', { name: '你好，部门成员', exact: true }).waitFor();
  passed('重置后强制修改密码，使用个人新密码登录');

  activePage = page;
  memberRow = page.getByRole('row').filter({ hasText: readerName });
  await memberRow.getByRole('button', { name: /^下\s*线$/ }).click();
  await confirm(page);
  await memberPage.reload();
  await memberPage.getByRole('heading', { name: '登录工作空间', exact: true }).waitFor();
  passed('管理员强制下线使已有浏览器会话失效');

  await page.getByRole('button', { name: '组织架构', exact: true }).click();
  await page.getByRole('row').filter({ hasText: 'RND' }).waitFor();
  await page.screenshot({ path: path.join(evidence, 'organization-desktop.png'), fullPage: true });
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.screenshot({ path: path.join(evidence, 'organization-mobile.png'), fullPage: true });
  passed('组织管理页面在手机宽度下局部滚动，页面保持适配');
  assert.equal(errors.length, 0);
  passed('浏览器全流程无未捕获异常');
  fs.writeFileSync(path.join(evidence, 'enterprise-browser-checks.json'), JSON.stringify({ date: '2026-11-14', environment: 'Edge + Java + isolated MySQL zhixu_security_test', checks, errors }, null, 2));
  console.log(`Enterprise browser workflow passed: ${checks.length} checks.`);
}

main().catch(async error => {
  let message = error.message;
  for (const secret of secrets) message = message.split(secret).join('[redacted]');
  console.error(message);
  if (activePage) await activePage.screenshot({ path: path.join(root, '.local/enterprise-failure.png'), fullPage: true }).catch(() => {});
  process.exitCode = 1;
}).finally(async () => {
  if (browser) await browser.close();
  for (const context of clients) await context.dispose();
});
