// Read-only public release smoke; no business records or permissions are changed.
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const origin = 'https://103.242.2.249:18443';
const secret = fs.readFileSync(path.join(root, '.local/zhixu-pilot-admin.txt'), 'utf8').match(/密码：([^\r\n]+)/)[1];
const checks = [];
async function main() {
  const browser = await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } });
  const page = await context.newPage();
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  async function get(route) { const result = await context.request.get(origin + '/api' + route); assert.equal(result.status(), 200, route); return result.json(); }
  try {
    const response = await page.goto(origin, { timeout: 90000 });
    assert.equal(response.status(), 200);
    await page.getByRole('button', { name: '登录页外观', exact: true }).waitFor();
    assert.ok(!(await page.locator('body').innerText()).includes('开发版本'));
    checks.push('Public HTTPS trusted by Edge; updated login loads without developer labels');
    await page.getByLabel('账号', { exact: true }).fill('admin');
    await page.getByLabel('密码', { exact: true }).fill(secret);
    const login = page.waitForResponse(r => r.url().endsWith('/api/auth/login') && r.request().method() === 'POST');
    await page.getByRole('button', { name: /^登\s*录$/ }).click();
    assert.equal((await login).status(), 200, 'Stored pilot administrator login');
    await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
    await page.locator('.workspace-metric').first().waitFor();
    assert.equal(await page.locator('.workspace-metric').count(), 4);
    assert.equal(await page.locator('.sidebar .user-block').count(), 0);
    const signals = await get('/workspace/signals');
    assert.ok(Array.isArray(signals.items));
    const dictionary = await get('/library-permissions');
    assert.equal(dictionary.permissions.length, 6);
    const libraries = await get('/libraries/manageable');
    assert.ok(libraries.every(l => l.permissions.includes('MANAGE') && ['INDEPENDENT_REVIEW', 'DIRECT_PUBLISH'].includes(l.publishMode)));
    checks.push('Public login, live dashboard, notification and permission endpoints respond');
    await page.getByRole('button', { name: '账号菜单', exact: true }).click();
    await page.getByRole('menuitem', { name: /外观/ }).hover();
    await page.getByRole('menuitem', { name: '深色', exact: true }).click();
    assert.equal(await page.locator('html').getAttribute('data-theme'), 'dark');
    await page.reload(); await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
    assert.equal(await page.locator('html').getAttribute('data-theme'), 'dark');
    checks.push('Production dark theme persists after reload');
    await page.getByRole('button', { name: /^通知/ }).click();
    const inbox = page.getByRole('dialog', { name: '通知', exact: true });
    await inbox.getByText('每类显示最近 20 项；已读不会完成待办。', { exact: true }).waitFor();
    await inbox.locator('.ant-drawer-close').click();
    await inbox.waitFor({ state: 'hidden' });
    await page.screenshot({ path: path.join(root, 'docs/evidence/pilot-workspace-public-desktop.png'), fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    await page.getByRole('button', { name: '管理与更多', exact: true }).click();
    await page.getByRole('menuitem', { name: '知识库管理', exact: true }).click();
    await page.getByRole('heading', { name: '知识库管理', exact: true }).waitFor();
    await page.getByRole('menuitem', { name: '知识库管理', exact: true }).waitFor({ state: 'hidden' });
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    assert.ok((await page.locator('.sidebar').boundingBox()).height < 160);
    await page.screenshot({ path: path.join(root, 'docs/evidence/pilot-workspace-public-mobile.png'), fullPage: true });
    checks.push('Production notification drawer and 390px administration menu/layout work');
    assert.deepEqual(errors, []);
    checks.push('No browser runtime errors');
    fs.writeFileSync(path.join(root, 'docs/evidence/pilot-workspace-public-smoke.json'), JSON.stringify({ recordedAt: new Date().toISOString(), origin, passed: checks.length, checks, businessMutations: false }, null, 2));
    console.log('Public workspace: ' + checks.length + ' smoke groups passed.');
  } finally { await browser.close(); }
}
main().catch(error => { console.error(String(error.stack || error).replaceAll(secret, '[redacted]')); process.exitCode = 1; });
