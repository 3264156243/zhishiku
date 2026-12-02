const { chromium, request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict'), crypto = require('crypto');
const root = path.resolve(__dirname, '..');
const config = Object.fromEntries(fs.readFileSync(path.join(root, '.local/e2e.properties'), 'utf8').split(/\r?\n/).filter(x => x.includes('=')).map(x => { const i = x.indexOf('='); return [x.slice(0, i), x.slice(i + 1)]; }));
const url = new URL(config['spring.datasource.url'].replace(/^jdbc:/, ''));
assert.equal(url.hostname, '127.0.0.1'); assert.equal(url.port, '3306'); assert.equal(url.pathname, '/zhixu_security_test');
const clients = [], checks = [], password = 'Qa1!' + crypto.randomBytes(24).toString('base64url');
let browser, page;
async function login(username, secret) {
  const context = await request.newContext({ baseURL: 'http://127.0.0.1:8081' }); clients.push(context);
  let csrf = await (await context.get('/api/auth/csrf')).json();
  assert.equal((await context.post('/api/auth/login', { form: { username, password: secret }, headers: { [csrf.headerName]: csrf.token } })).status(), 200);
  csrf = await (await context.get('/api/auth/csrf')).json(); return { context, headers: { [csrf.headerName]: csrf.token } };
}
async function get(actor, url) { const r = await actor.context.get(url); assert.equal(r.status(), 200, url); return r.json(); }
async function change(actor, method, url, data) { const r = await actor.context[method](url, { headers: actor.headers, data }); assert.ok(r.ok(), method + ' ' + url + ': ' + r.status()); return r; }
async function until(predicate, label) { const end = Date.now() + 20000; while (Date.now() < end) { if (await predicate()) return; await new Promise(r => setTimeout(r, 150)); } throw new Error('Timed out: ' + label); }
async function setup(prefix) {
  const owner = await login('admin', config['knowledge.bootstrap.password']);
  const editorName = 'qa_' + prefix + '_editor';
  await change(owner, 'post', '/api/admin/users', { username: editorName, displayName: '专项编辑', password });
  const editorId = (await get(owner, '/api/admin/users')).find(x => x.username === editorName).id;
  const editor = await login(editorName, password);
  const library = (await (await change(owner, 'post', '/api/libraries', { name: prefix === 'classification' ? '归类历史验证库' : '提醒策略验证库', description: '独立测试数据' })).json()).id;
  await change(owner, 'put', `/api/libraries/${library}/members`, { userId: editorId, role: 'EDITOR', canDownload: true });
  return { owner, editor, editorId, editorName, library };
}
async function upload(editor, owner, library, title) {
  const r = await editor.context.post(`/api/libraries/${library}/documents`, { headers: editor.headers, multipart: { file: { name: title + '.txt', mimeType: 'text/plain', buffer: Buffer.from(title + '正文') } } }); assert.equal(r.status(), 200);
  const id = (await r.json()).id;
  await change(editor, 'post', `/api/documents/${id}/transition`, { version: 0, action: 'submit' });
  await change(owner, 'post', `/api/documents/${id}/transition`, { version: 1, action: 'approve' }); return id;
}
async function openUi(username = 'admin', secret = config['knowledge.bootstrap.password']) {
  browser ??= await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  await page.goto('http://127.0.0.1:5174'); await page.getByLabel('账号', { exact: true }).fill(username);
  await page.getByLabel('密码', { exact: true }).fill(secret); await page.getByRole('button', { name: /^登\s*录$/ }).click();
  return page;
}
async function stableDrawer(drawer, width, height) {
  let previous = '', samples = 0, observed;
  await until(async () => {
    const boxes = await Promise.all(['.ant-drawer-content-wrapper', '.ant-drawer-title', '.ant-drawer-close'].map(x => drawer.locator(x).boundingBox()));
    if (boxes.some(b => !b || b.x < -.5 || b.y < -.5 || b.x + b.width > width + .5 || b.y + b.height > height + .5) || boxes[0].width < Math.min(900, width) - 1) { samples = 0; return false; }
    const current = JSON.stringify(boxes.map(b => [b.x, b.y, b.width, b.height].map(x => Math.round(x * 100) / 100)));
    samples = current === previous ? samples + 1 : 1; previous = current;
    observed = { width, height, boxes, stableSamples: samples }; return samples >= 3;
  }, 'drawer geometry stable'); return observed;
}
function passed(name) { checks.push({ name, result: 'passed' }); }
function report(name, extra = {}) {
  const now = new Date();
  const date = [now.getFullYear(), String(now.getMonth() + 1).padStart(2, '0'), String(now.getDate()).padStart(2, '0')].join('-');
  fs.writeFileSync(path.join(root, `docs/evidence/${name}-e2e-summary.json`), JSON.stringify({ date, recordedAt: now.toISOString(), schema: 'zhixu_security_test', passed: checks.length, failed: 0, checks, ...extra }, null, 2));
  console.log(name + ': ' + checks.length + ' checks passed.');
}
function run(main, name) { main().catch(async error => { if (page) await page.screenshot({ path: path.join(root, '.local/' + name + '-failure.png'), fullPage: true }).catch(() => {}); console.error(String(error.stack || error).replaceAll(password, '[redacted]').replaceAll(config['knowledge.bootstrap.password'], '[redacted]')); process.exitCode = 1; }).finally(async () => { if (browser) await browser.close(); for (const c of clients) await c.dispose(); }); }
module.exports = { fs, path, root, config, assert, password, login, get, change, until, setup, upload, openUi, stableDrawer, passed, report, run };
