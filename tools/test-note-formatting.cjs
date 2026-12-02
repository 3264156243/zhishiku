const fs = require('fs'), path = require('path'), vm = require('vm'), assert = require('assert/strict');
const root = path.resolve(__dirname, '..');
const ts = require(path.join(root, 'frontend/node_modules/typescript'));
const source = fs.readFileSync(path.join(root, 'frontend/src/components/noteFormatting.ts'), 'utf8');
const compiled = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } });
const context = { exports: {} };
vm.runInNewContext(compiled.outputText, context);
const { formatSelection, insertBlock, writingStructures } = context.exports;
const checks = [];
function test(name, run) { run(); checks.push({ name, result: 'passed' }); }
test('bold preserves surrounding text and toggles the selected content', () => {
  const first = formatSelection('前文重点后文', { start: 2, end: 4 }, 'bold');
  assert.equal(first.content, '前文**重点**后文');
  assert.equal(first.content.slice(first.start, first.end), '重点');
  assert.equal(formatSelection(first.content, first, 'bold').content, '前文重点后文');
});
test('empty selection inserts an editable placeholder', () => {
  const edit = formatSelection('前后', { start: 1, end: 1 }, 'italic');
  assert.equal(edit.content, '前*强调文字*后');
  assert.equal(edit.content.slice(edit.start, edit.end), '强调文字');
});
test('heading formatting applies to complete lines and preserves the next unselected line', () => {
  const edit = formatSelection('第一行\n第二行\n第三行', { start: 1, end: 8 }, 'heading');
  assert.equal(edit.content, '## 第一行\n## 第二行\n第三行');
  assert.equal(formatSelection(edit.content, edit, 'heading').content, '第一行\n第二行\n第三行');
});
test('unordered and ordered lists toggle without changing the following line', () => {
  const bullet = formatSelection('甲\n乙\n丙', { start: 0, end: 4 }, 'bullet');
  assert.equal(bullet.content, '- 甲\n- 乙\n丙');
  assert.equal(formatSelection(bullet.content, bullet, 'bullet').content, '甲\n乙\n丙');
  assert.equal(formatSelection('甲\n乙', { start: 0, end: 3 }, 'number').content, '1. 甲\n2. 乙');
});
test('task and quote commands support multiple lines and checked tasks', () => {
  const task = formatSelection('甲\n乙', { start: 0, end: 3 }, 'task');
  assert.equal(task.content, '- [ ] 甲\n- [ ] 乙');
  assert.equal(formatSelection('- [x] 甲', { start: 0, end: 7 }, 'task').content, '甲');
  assert.equal(formatSelection('甲\n乙', { start: 0, end: 3 }, 'quote').content, '> 甲\n> 乙');
});
test('code blocks use a longer fence than existing source backticks', () => {
  const edit = formatSelection('前文\n```js\n内容\n```\n后文', { start: 3, end: 16 }, 'code');
  assert.ok(edit.content.includes('````\n'));
  assert.ok(edit.content.startsWith('前文') && edit.content.endsWith('后文'));
});
test('links escape source labels and select only the URL placeholder', () => {
  const edit = formatSelection('甲[乙]', { start: 0, end: 4 }, 'link');
  assert.equal(edit.content, '[甲\\[乙\\]](https://)');
  assert.equal(edit.content.slice(edit.start, edit.end), 'https://');
});
test('table insertion escapes pipes and keeps surrounding text', () => {
  const edit = formatSelection('前甲|乙后', { start: 1, end: 4 }, 'table');
  assert.ok(edit.content.includes('| 甲\\|乙 | 待补充 |'));
  assert.ok(edit.content.startsWith('前\n\n') && edit.content.endsWith('\n\n后'));
});
test('selection offsets inside surrogate pairs do not split emoji', () => {
  const edit = formatSelection('😀数据', { start: 1, end: 1 }, 'bold');
  assert.equal(edit.content, '**😀**数据');
});
test('writing blocks append to the existing document with paragraph separation', () => {
  for (const structure of writingStructures) {
    const edit = insertBlock('原有正文😀', { start: 6, end: 6 }, structure.content);
    assert.ok(edit.content.startsWith('原有正文😀\n\n'));
    assert.ok(edit.content.endsWith(structure.content));
  }
});
test('out-of-range selections are clamped to the document', () => {
  const edit = formatSelection('正文', { start: -5, end: 999 }, 'bold');
  assert.equal(edit.content, '**正文**');
});
test('existing Markdown and whitespace survive edits outside the selection', () => {
  const content = '# 旧标题\n\n```\n<script>文字</script>\n```\n\n末尾😀\n';
  const offset = content.indexOf('末尾');
  const edit = formatSelection(content, { start: offset, end: offset + 2 }, 'bold');
  assert.equal(edit.content, content.slice(0, offset) + '**末尾**' + content.slice(offset + 2));
});
fs.writeFileSync(path.join(root, 'docs/evidence/note-formatting-unit.json'), JSON.stringify({
  date: '2026-11-15', recordedAt: new Date().toISOString(), passed: checks.length, failed: 0, checks,
  sourceSha256: require('crypto').createHash('sha256').update(source).digest('hex'),
}, null, 2));
console.log(`Note formatting: ${checks.length} checks passed.`);
