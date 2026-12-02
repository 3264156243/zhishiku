const { assert, password, setup, upload, login, get, change, passed, report, run } =
  require('./governance-e2e-support.cjs');

const route = '/api/admin/directory-sync';

async function main() {
  const { owner, editor, library } = await setup('directorysync');
  const secondLibrary = (await (await change(owner, 'post', '/api/libraries',
    { name: '目录新部门库', description: '' })).json()).id;
  const oldDocument = await upload(editor, owner, library, '目录原部门资料');
  // The same fixture editor publishes the second library's test document.
  const editorId = (await get(editor, '/api/auth/me')).id;
  await change(owner, 'put', '/api/libraries/' + secondLibrary + '/members',
    { userId: editorId, role: 'EDITOR' });
  const newDocument = await upload(editor, owner, secondLibrary, '目录新部门资料');
  const departments = {};
  for (const [code, name] of [['sync-old','原部门'], ['sync-new','新部门']]) {
    await change(owner, 'post', '/api/admin/departments', { code, name });
    departments[code] = (await get(owner, '/api/admin/departments')).find(row => row.code === code).id;
  }
  for (const [target, code] of [[library,'sync-old'], [secondLibrary,'sync-new']]) {
    const shares = '/api/libraries/' + target + '/department-shares';
    const { version } = await get(owner, shares);
    await change(owner, 'put', shares,
      { departmentId: departments[code], role: 'READER', canDownload: false, version });
  }

  const post = async (path, data, status = 200) => {
    const response = await owner.context.post(route + path, { headers: owner.headers, data });
    assert.equal(response.status(), status, path);
    return response.json();
  };
  const start = (fromCursor, toCursor, expectedPeople) => post('', { fromCursor, toCursor, expectedPeople });
  const stage = (id, number, last, changes, status) => post('/' + id + '/pages', { number, last, changes }, status);
  const commit = (id, status) => post('/' + id + '/commit', undefined, status);
  const incomplete = id => post('/' + id + '/incomplete');
  const overview = () => get(owner, route);
  const members = async () => (await get(owner, '/api/admin/users')).filter(user => user.username.startsWith('qa_sync_'));
  const person = (number, revision = 1, departmentCode = 'sync-old') => ({
    externalId: 'fixture-' + number, revision, action: 'UPSERT', username: 'qa_sync_' + number,
    displayName: '目录人员' + number, departmentCode,
  });
  const leave = (number, revision) => ({ externalId: 'fixture-' + number, revision, action: 'LEAVE' });

  assert.equal((await editor.context.get(route)).status(), 403);
  assert.equal((await owner.context.post(route, { data: { fromCursor: 0, toCursor: 1, expectedPeople: 0 } })).status(), 403);
  const initial = await start(0, 1, 100);
  const roster = Array.from({ length: 100 }, (_, i) => person(i + 1));
  await stage(initial.id, 1, false, [roster[0]], 409);
  await stage(initial.id, 0, false, roster.slice(0, 50));
  assert.equal((await members()).length, 0);
  assert.equal((await overview()).cursor, 0);
  await commit(initial.id, 409);
  await stage(initial.id, 1, true, roster.slice(50));
  assert.equal((await members()).length, 0);
  const results = await Promise.all([commit(initial.id), commit(initial.id)]);
  assert.equal(results[0].appliedPeople, 100);
  assert.deepEqual(results[0], results[1]);
  const created = await members();
  assert.equal(created.length, 100);
  assert.equal(new Set(created.map(user => user.id)).size, 100);
  assert.ok(created.every(user => !user.enabled && user.mustChangePassword && user.departmentId === departments['sync-old']));
  assert.equal((await overview()).cursor, 1);
  assert.equal((await commit(initial.id)).state, 'COMMITTED');
  assert.equal((await members()).length, 100);
  passed('100 人分两页暂存并一次提交，身份唯一，新账号默认停用，重复提交返回原结果');

  async function activate(number, newPassword) {
    const user = created.find(member => member.username === 'qa_sync_' + number);
    await change(owner, 'post', '/api/admin/users/' + user.id + '/password', { newPassword: password });
    await change(owner, 'patch', '/api/admin/users/' + user.id + '/enabled', { enabled: true });
    const initialLogin = await login(user.username, password);
    await change(initialLogin, 'post', '/api/auth/password', { currentPassword: password, newPassword });
    return login(user.username, newPassword);
  }
  const relocated = await activate(1, password + 'moved');
  const departing = await activate(2, password + 'departed');
  assert.equal((await relocated.context.get('/api/documents/' + oldDocument)).status(), 200);
  assert.equal((await relocated.context.get('/api/documents/' + newDocument)).status(), 404);
  const transfer = await start(1, 2, 1);
  await stage(transfer.id, 0, true, [person(1, 2, 'sync-new')]);
  await commit(transfer.id);
  assert.equal((await get(relocated, '/api/auth/me')).departmentId, departments['sync-new']);
  assert.equal((await relocated.context.get('/api/documents/' + oldDocument)).status(), 404);
  assert.equal((await relocated.context.get('/api/documents/' + newDocument)).status(), 200);
  assert.equal((await members()).find(user => user.username === 'qa_sync_1').id, created.find(user => user.username === 'qa_sync_1').id);
  passed('调岗复用原用户编号，既有登录立即按新部门计算文档权限');

  const failed = await start(2, 3, 2);
  await stage(failed.id, 0, false, [leave(2, 2)]);
  await stage(failed.id, 1, true, [], 400);
  assert.equal((await incomplete(failed.id)).state, 'INCOMPLETE');
  assert.equal((await overview()).cursor, 2);
  assert.equal((await departing.context.get('/api/documents/' + oldDocument)).status(), 200);
  assert.equal((await members()).length, 100);
  passed('末页中断标记不完整，先前传入的离职记录及缺失人员均未被停用');

  const resumed = await start(2, 3, 2);
  await stage(resumed.id, 0, true, [leave(2, 2), person(3, 2, 'sync-new')]);
  assert.equal((await commit(resumed.id)).appliedPeople, 2);
  assert.equal((await departing.context.get('/api/auth/me')).status(), 401);
  const replay = await start(3, 4, 2);
  await stage(replay.id, 0, true, [leave(2, 2), person(1, 1)]);
  const repeated = await commit(replay.id);
  assert.equal(repeated.appliedPeople, 0);
  assert.equal(repeated.skippedPeople, 2);
  const events = await get(owner, '/api/admin/audit');
  assert.equal(events.filter(row => row.action === 'DIRECTORY_ACCOUNT_DISABLED').length, 1);
  assert.equal((await members()).length, 100);
  assert.equal((await overview()).cursor, 4);
  passed('从原游标补跑后离职人员旧会话失效，重放及过期事件跳过');

  const conflict = await start(4, 5, 2);
  await stage(conflict.id, 0, true, [person(3, 3, 'sync-old'), { ...person(999), username: 'admin' }]);
  await commit(conflict.id, 409);
  assert.equal((await overview()).cursor, 4);
  assert.equal((await members()).find(user => user.username === 'qa_sync_3').departmentId, departments['sync-new']);
  assert.equal((await get(owner, '/api/auth/me')).username, 'admin');
  await incomplete(conflict.id);
  passed('外部身份与本地账号名冲突时整批回滚，本地管理员与游标保持原状');
  report('directory-sync', { fixtureUsers: 100, stagedPages: 2, lastCursor: 4, adapter: 'synthetic paged directory input via administrator HTTP' });
}

run(main, 'directory-sync');
