// node tools/department-sharing-acceptance-e2e.cjs masking
const assert = require('node:assert/strict');
module.exports = async ({ call, admin, editor, bookmark, openAs, screenshot, pass, button, body }) => {
  const title = '脱敏演练';
  const masked = '138＊＊＊＊8000';
  const original = '13800138000';
  const reader = await openAs(editor, bookmark);
  await reader.getByText('脱敏模式 · 仅显示提取文字').waitFor();
  await reader.getByText(new RegExp(masked)).first().waitFor();
  assert(!(await reader.locator('body').innerText()).includes(original));
  await screenshot(reader, 'restricted-reader');
  pass('员工阅读器展示脱敏提取文字，未显示明文号码');
  const note = await call(editor, 'post', '/notes', { title, content: body, version: 0 });
  const page = await openAs(editor, '/workspace/notes/' + note.id, 390);
  await page.getByText('内容已脱敏，仅可阅读和导出脱敏文本。').waitFor();
  assert.equal(await page.locator('textarea:visible').count(), 0);
  assert(!(await page.locator('body').innerText()).includes(original));
  await screenshot(page, 'restricted-note-mobile');
  const [file] = await Promise.all([page.waitForEvent('download'),
    page.getByRole('button', {name: /导出 Markdown/}).click()]);
  const data = require('node:fs').readFileSync(await file.path(), 'utf8');
  assert(data.includes(masked) && !data.includes(original));
  pass('手机宽度下笔记只读，实际下载的 Markdown 包含掩码');
  await call(admin, 'post', '/notes', { title, content: body, version: 0 });
  const consolePage = await openAs(admin, '/');
  await button(consolePage.getByRole('navigation', { name: '主导航' }), '我的笔记').click();
  await consolePage.locator('.notes-list').getByText(title, {exact:true}).click();
  await consolePage.getByText('内容已脱敏，仅可阅读和导出脱敏文本。').waitFor();
  assert(!(await consolePage.locator('body').innerText()).includes(original));
  await screenshot(consolePage, 'restricted-console-note');
  pass('管理端未配置豁免时同样进入只读脱敏模式');
};
