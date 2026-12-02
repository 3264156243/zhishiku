// Read-only public verification of knowledge quality and the existing workspace.
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs = require('fs'), path = require('path'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..'), origin = 'https://103.242.2.249:18443';
const secret = fs.readFileSync(path.join(root, '.local/zhixu-pilot-admin.txt'), 'utf8').match(/密码：([^\r\n]+)/)[1];
const builtinAnswer = process.argv.includes('--builtin-answer');
const scopedAnswer = builtinAnswer || process.argv.includes('--scoped-answer');
const managedAnswer = scopedAnswer || process.argv.includes('--managed-answer');
const answerReviews = managedAnswer || process.argv.includes('--evaluation-answer');
const permissionTrials = answerReviews || process.argv.includes('--evaluation-permission');
const evaluationRun = permissionTrials || process.argv.includes('--evaluation-run');
const evidenceName = builtinAnswer ? 'pilot-builtin-answer' : scopedAnswer ? 'pilot-scoped-answer' : managedAnswer ? 'pilot-managed-answer' : answerReviews ? 'pilot-evaluation-answer' : permissionTrials ? 'pilot-evaluation-permission' : evaluationRun ? 'pilot-evaluation-run' : 'pilot-knowledge-quality';
const checks = [], skipped = [];
async function main() {
  const browser = await chromium.launch({ executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', headless: true });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } });
  const page = await context.newPage(), errors = [];
  page.on('pageerror', error => errors.push(error.message));
  async function get(route) { const response = await context.request.get(origin + '/api' + route); assert.equal(response.status(), 200, route); return response.json(); }
  try {
    assert.equal((await page.goto(origin, { timeout: 90000 })).status(), 200);
    await page.getByRole('button', { name: '切换外观', exact: true }).waitFor();
    await page.getByLabel('账号', { exact: true }).fill('admin');
    await page.getByLabel('密码', { exact: true }).fill(secret);
    const response = page.waitForResponse(r => r.url().endsWith('/api/auth/login') && r.request().method() === 'POST');
    await page.getByRole('button', { name: /^登\s*录$/ }).click();
    assert.equal((await response).status(), 200);
    await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
    assert.equal(await page.locator('.topbar').getByRole('button', { name: '切换外观', exact: true }).count(), 1);
    checks.push('Trusted public HTTPS, login and standalone topbar appearance control');
    await page.getByRole('button', { name: '切换外观', exact: true }).click();
    await page.getByRole('menuitem', { name: '深色', exact: true }).click();
    await page.reload(); await page.getByRole('button', { name: '账号菜单', exact: true }).waitFor();
    assert.equal(await page.locator('html').getAttribute('data-theme'), 'dark');
    assert.equal(await page.evaluate(() => getComputedStyle(document.documentElement).getPropertyValue('--canvas').trim()), '#292b2c');
    await page.getByRole('button', { name: '账号菜单', exact: true }).click();
    assert.equal(await page.getByRole('menuitem', { name: /外观/ }).count(), 0);
    await page.keyboard.press('Escape');
    checks.push('Soft graphite theme persists; account menu has no duplicate appearance entry');
    assert.ok(Array.isArray((await get('/workspace/signals')).items));
    assert.equal((await get('/library-permissions')).permissions.length, 6);
    checks.push('Live notification and permission endpoints retain their contracts');
    const navigation = page.getByRole('navigation', { name: '主导航' });
    await page.locator('.nav-secondary > summary').click();
    await navigation.getByRole('button', { name: '访问申请', exact: true }).click();
    await page.getByRole('tab', { name: '我的申请', exact: true }).waitFor();
    assert.ok(Array.isArray((await get('/access-requests/mine')).items));
    await page.getByRole('tab', { name: '待我审批', exact: true }).click();
    assert.ok(Array.isArray((await get('/access-requests/incoming')).items));
    checks.push('Public access request page and current-authorized incoming inbox load');
    await navigation.getByRole('button', { name: '用户组', exact: true }).click();
    await page.getByRole('button', { name: '创建用户组', exact: true }).waitFor();
    assert.ok(Array.isArray((await get('/admin/user-groups')).items));
    await page.screenshot({ path: path.join(root, `docs/evidence/${evidenceName}-groups.png`), fullPage: true });
    await navigation.getByRole('button', { name: '知识库管理', exact: true }).click();
    const manageable = await get('/libraries/manageable');
    if (manageable.length) await page.getByRole('button', { name: '访问设置', exact: true }).first().waitFor();
    checks.push('Public enterprise group directory and library access controls are present without creating grants');
    await navigation.getByRole('button', { name: '知识统计', exact: true }).click();
    await page.getByRole('tab', { name: '知识资产', exact: true }).waitFor();
    const assetStats = await get('/statistics/assets');
    assert.ok(assetStats.libraries >= 1 && assetStats.documents >= 1);
    await page.locator('dl[aria-label="资产汇总"]').waitFor();
    await page.screenshot({ path: path.join(root, `docs/evidence/${evidenceName}-assets.png`), fullPage: true });
    await page.getByRole('tab', { name: '检索与问答', exact: true }).click();
    await page.getByText(/记录始于/).waitFor();
    const usageStats = await get('/statistics/usage');
    assert.ok(usageStats.collectionStartedAt && !('items' in usageStats));
    assert.ok(!('actors' in usageStats) && !('queries' in usageStats));
    checks.push('Public authorized asset counts and privacy-preserving usage summaries load with collection start');
    if (managedAnswer) {
      await navigation.getByRole('button', { name: '检索与模型配置', exact: true }).click();
      await page.getByRole('button', { name: '模型接入', exact: true }).click();
      const dialog = page.getByRole('dialog', { name: '模型接入', exact: true });
      await dialog.getByLabel('模型 ID', { exact: true }).waitFor();
      assert.equal(await dialog.getByLabel('API 密钥', { exact: true }).inputValue(), '');
      const state = await get('/admin/answer-provider');
      assert.ok(state.available);
      if (scopedAnswer) assert.ok(Array.isArray(state.libraryIds));
      else assert.ok(!state.enabled && !state.keyConfigured);
      assert.ok(!('apiKey' in state));
      await page.keyboard.press('Escape');
      await dialog.waitFor({ state: 'hidden' });
      checks.push('Cloud administrator provider drawer keeps the credential write-only');
    }
    if (builtinAnswer) {
      await navigation.getByRole('button', { name: '提示词模板', exact: true }).click();
      await page.getByText('未发布自定义问答模板时使用系统默认模板。', { exact: false }).waitFor();
      const template = await get('/admin/prompt-templates/QA');
      assert.ok(template.publishedRevision === null || Number.isInteger(template.publishedRevision));
      checks.push('Cloud prompt settings explain the built-in fallback and the preference for a published template');
    }
    const libraries = await get('/libraries'); let target;
    assert.ok(libraries.length > 0, 'existing readable library');
    if (scopedAnswer) {
      await navigation.getByRole('button', { name: '搜索资料', exact: true }).click();
      await page.getByRole('combobox', { name: '搜索知识库', exact: true }).waitFor();
      const sample=await get(`/search/fulltext?q=synthetic-scope-probe-8725&libraryIds=${libraries[0].id}`);
      assert.ok(Array.isArray(sample.items));
      await navigation.getByRole('button', { name: '知识问答', exact: true }).click();
      await page.getByRole('combobox', { name: '新会话的知识库', exact: true }).waitFor();
      const closedMenu = page.locator('.nav-secondary:not([open]) > summary');
      if (await closedMenu.count()) await closedMenu.click();
      checks.push('Public search and conversation share the readable-library selection interface');
    }
    await navigation.getByRole('button', { name: '知识质量', exact: true }).click();
    await page.getByRole('tab', { name: '标准问答评测集', exact: true }).waitFor();
    const qualityLibrary = libraries[0].id;
    const evaluationSets = (await get(`/libraries/${qualityLibrary}/evaluation-sets`)).items;
    assert.ok(Array.isArray(evaluationSets));
    if (permissionTrials) {
      await page.getByRole('button', { name: '我的权限验证', exact: true }).click();
      const inbox = page.getByRole('dialog', { name: '我的权限验证', exact: true });
      await inbox.getByText('暂无待执行的验证任务', { exact: true }).waitFor();
      assert.deepEqual(await get('/evaluation-permission-tasks'), []);
      await page.keyboard.press('Escape');
      await inbox.waitFor({ state: 'hidden' });
      checks.push('Public permission task drawer and authenticated inbox load without test data');
    }
    if (evaluationRun) {
      const frozen = evaluationSets.find(set => set.latestFrozen > 0);
      let completedRun;
      if (frozen) {
        const runs = await get(`/libraries/${qualityLibrary}/evaluation-sets/${frozen.id}/runs?snapshot=${frozen.latestFrozen}`);
        assert.ok(Array.isArray(runs.items));
        completedRun = runs.items.find(run => run.status === 'COMPLETE');
      } else {
        const probe = await context.request.get(origin + `/api/libraries/${qualityLibrary}/evaluation-sets/0/runs?snapshot=0`);
        assert.equal(probe.status(), 400);
        assert.equal((await probe.json()).message, '请选择冻结版评测集');
        skipped.push('No pilot frozen set was available for runtime evaluation; creation and execution were tested against disposable MySQL');
      }
      checks.push('Public retrieval evaluation route recognizes the frozen-version contract');
      if (answerReviews) {
        if (completedRun) {
          const summary = await get(`/libraries/${qualityLibrary}/evaluation-sets/${frozen.id}/runs/${completedRun.id}/answers?snapshot=${frozen.latestFrozen}`);
          assert.ok(Array.isArray(summary.rows) && Number.isInteger(summary.accurateCitations.denominator));
        } else {
          const invalid = await context.request.get(origin + `/api/libraries/${qualityLibrary}/evaluation-sets/0/runs/0/answers?snapshot=0`);
          assert.equal(invalid.status(), 400);
          assert.equal((await invalid.json()).message, '请选择冻结版评测集');
          skipped.push('No completed pilot run for answer review; linking and scoring were verified in disposable MySQL');
        }
        checks.push('Public evaluation answer route operates within the frozen-run contract');
      }
    }
    for (const [tab, inbox] of [['我的知识缺口', false], ['缺口处理', true]]) {
      await page.getByRole('tab', { name: tab, exact: true }).click();
      assert.ok(Array.isArray((await get(`/libraries/${qualityLibrary}/knowledge-gaps?inbox=${inbox}`)).items));
    }
    checks.push('Quality navigation and evaluation, personal submission and manager inbox endpoints load');
    for (const library of libraries.slice(0, 3)) {
      const documents = await get(`/libraries/${library.id}/documents`);
      const doc = documents.find(d => d.parseState === 'READY' && /\.(txt|md|pdf|docx|xlsx|pptx|png|jpe?g)$/i.test(d.filename));
      if (doc) { target = { library, doc }; break; }
    }
    if (target) {
      await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '知识库', exact: true }).click();
      await page.locator('.library-card').filter({ has: page.getByRole('heading', { name: target.library.name, exact: true }) }).click();
      await page.locator('button.document-link').filter({ hasText: target.doc.title }).first().click();
      const reader = page.getByRole('main', { name: '资料阅读器', exact: true });
      await reader.waitFor();
      const extension = target.doc.filename.split('.').pop().toLowerCase();
      if (extension === 'md') await reader.locator('.note-markdown-preview').waitFor({ timeout: 90000 });
      else if (extension === 'txt') await reader.locator('.source-text').waitFor();
      else if (['pdf', 'png', 'jpg', 'jpeg'].includes(extension)) {
        await reader.locator('.source-image').waitFor({ timeout: 90000 });
        await reader.locator('.source-image').evaluate(img => img.complete ? undefined : new Promise((resolve, reject) => { img.onload = resolve; img.onerror = reject; }));
      } else await reader.frameLocator('iframe.source-office').locator('body').waitFor({ timeout: 90000 });
      const box = await reader.boundingBox(); assert.ok(box.x === 0 && box.width === 1440 && box.height === 1000);
      assert.equal(await page.getByRole('navigation', { name: '主导航' }).isVisible(), false);
      await reader.getByRole('button', { name: '资料信息', exact: true }).click();
      const info = page.getByRole('dialog', { name: '资料信息', exact: true }); await info.waitFor();
      assert.equal(await info.getAttribute('aria-modal'), 'false');
      await info.getByRole('button', { name: '关闭浮动面板', exact: true }).click();
      await page.screenshot({ path: path.join(root, `docs/evidence/${evidenceName}-desktop.png`), fullPage: true });
      checks.push('Existing authorized original opens in full-window reader with nonmodal information panel');
      await page.setViewportSize({ width: 390, height: 844 });
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
      await reader.getByRole('button', { name: '资料信息', exact: true }).click();
      await info.waitFor(); const mobile = await info.boundingBox();
      assert.ok(mobile.x >= 0 && mobile.x + mobile.width <= 390 && mobile.y + mobile.height <= 844);
      await page.screenshot({ path: path.join(root, `docs/evidence/${evidenceName}-mobile.png`), fullPage: true });
      await info.getByRole('button', { name: '关闭浮动面板', exact: true }).click();
      await reader.getByRole('button', { name: '返回资料列表', exact: true }).click();
      await page.getByRole('navigation', { name: '主导航' }).waitFor();
      checks.push('390px reader and bounded floating panel work; return restores the knowledge-library view');
    } else skipped.push('No ready authorized original exists in the first three pilot libraries; full reader flows were tested in the disposable environment');
    assert.deepEqual(errors, []); checks.push('No browser runtime errors');
    fs.writeFileSync(path.join(root, `docs/evidence/${evidenceName}-smoke.json`), JSON.stringify({ recordedAt: new Date().toISOString(), origin, passed: checks.length, checks, skipped, businessMutations: false }, null, 2));
    console.log(`Public knowledge quality: ${checks.length} groups passed; ${skipped.length} scoped checks skipped.`);
  } finally { await browser.close(); }
}
main().catch(error => { console.error(String(error.stack || error).replaceAll(secret, '[redacted]')); process.exitCode = 1; });
