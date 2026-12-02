import assert from 'node:assert/strict';
import { compareLines } from '../frontend/src/revisionDiff.ts';
const checks = [];
function checked(name, before, after, verify) {
  const result = compareLines(before, after);
  assert.equal(result.status, 'ready');
  const rebuild = kind => result.rows.filter(row => row.kind !== kind).map(row => row.text + (row.ending === 'CRLF' ? '\r\n' : row.ending === 'LF' ? '\n' : '')).join('');
  assert.equal(rebuild('added'), before);
  assert.equal(rebuild('removed'), after);
  verify(result);
  checks.push({ name, result: 'passed' });
}
checked('中文新增删除及原始文本精确重建', '共有\n旧行\n', '共有\n新行\n', result => { assert.equal(result.added, 1); assert.equal(result.removed, 1); });
checked('相同文本与行号', '相同\n', '相同\n', result => { assert.equal(result.added + result.removed, 0); assert.equal(result.rows[0].oldLine, 1); assert.equal(result.rows[0].newLine, 1); });
checked('空文本', '', '', result => assert.equal(result.rows.length, 0));
checked('空白行及首尾空格保留', '\n  甲\n\n', '\n甲 \n\n', result => assert.ok(result.added > 0));
checked('补充平面Unicode及HTML按文本处理', '😀<script>a</script>\n', '界😀<img src=x>\n', result => assert.ok(result.rows.some(row => row.text.includes('<img'))));
checked('行尾换行变化', '内容', '内容\n', result => assert.ok(result.rows.some(row => row.ending === 'NONE')));
checked('Windows与Unix换行变化', '甲\r\n乙\r\n', '甲\n乙\n', result => assert.ok(result.rows.some(row => row.ending === 'CRLF')));
checked('插入首行后新旧行号对应', '甲\n乙\n', '新\n甲\n乙\n', result => { const row = result.rows.find(row => row.text === '乙'); assert.equal(row.oldLine, 2); assert.equal(row.newLine, 3); });
assert.equal(compareLines('甲'.repeat(2_000_001), '').status, 'limited'); checks.push({ name: '长正文限制可返回全文入口', result: 'passed' });
assert.equal(compareLines('甲\n'.repeat(20_001), '').status, 'limited'); checks.push({ name: '超量行数限制', result: 'passed' });
assert.equal(compareLines(Array.from({ length: 2500 }, (_, i) => '旧'+i).join('\n'), Array.from({ length: 2500 }, (_, i) => '新'+i).join('\n')).status, 'limited'); checks.push({ name: '高差异复杂度有界退出', result: 'passed' });
const fs = await import('node:fs');
fs.writeFileSync(new URL('../docs/evidence/revision-diff-unit.json', import.meta.url), JSON.stringify({ date: '2026-11-14', passed: checks.length, failed: 0, checks }, null, 2));
console.log(checks.length + ' line diff checks passed.');
