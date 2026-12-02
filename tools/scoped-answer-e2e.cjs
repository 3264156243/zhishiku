const { randomUUID } = require('crypto');
const { fs, path, root, assert, setup, get, change, openUi, password, passed, report, run } = require('./governance-e2e-support.cjs');

async function main() {
  const settings = Object.fromEntries(fs.readFileSync(path.join(root,'.local/answer-provider.properties'),'utf8')
    .split(/\r?\n/).filter(line=>line.includes('=')).map(line=>[line.slice(0,line.indexOf('=')),line.slice(line.indexOf('=')+1)]));
  const { owner, editor, editorId, editorName, library:a }=await setup('scoped');
  async function library(name) {
    const lib=await (await change(owner,'post','/api/libraries',{name,description:'合成夹具'})).json();
    await change(owner,'put',`/api/libraries/${lib.id}/members`,{userId:editorId,role:'EDITOR',canDownload:true});
    return lib.id;
  }
  const b=await library('获准测试库 B');
  const c=await library('仅站内测试库 C');
  const code='ScopeFixture';
  const names=['ScopeFixture 授权合成资料 A','ScopeFixture 授权合成资料 B','ScopeFixture 站内合成资料 C'];
  const values=['ALPHA-3814','BETA-2758','LOCAL-5198'];
  async function publish(id,name,value) {
    const uploaded=await editor.context.post(`/api/libraries/${id}/documents`,{headers:editor.headers,multipart:{
      file:{name:name+'.txt',mimeType:'text/plain',buffer:Buffer.from(`${code} 合成案例中的测试代号为 ${value}。`)}
    }});
    assert.equal(uploaded.status(),200);
    const document=(await uploaded.json()).id;
    await change(editor,'post',`/api/documents/${document}/transition`,{version:0,action:'submit'});
    await change(owner,'post',`/api/documents/${document}/transition`,{version:1,action:'approve'});
    return document;
  }
  const documents=[];
  for(const [index,id] of [a,b,c].entries()) documents.push(await publish(id,names[index],values[index]));
  const provider='/api/admin/answer-provider';
  let config=await (await change(owner,'put',provider,{version:0,
    baseUrl:settings['knowledge.answer.base-url'],model:settings['knowledge.answer.model'],
    apiKey:settings['knowledge.answer.api-key'],libraryIds:[a,b]})).json();
  assert.deepEqual(config.libraryIds,[a,b]);
  config=await (await change(owner,'post',provider+'/test',{version:config.version})).json();
  await change(owner,'post',provider+'/activation',{version:config.version,enabled:true});
  const qa='/api/admin/prompt-templates/QA';
  const template=await (await change(owner,'put',qa,{version:(await get(owner,qa)).version,
    systemPrompt:'遇到 ScopeFixture 时，用一句话清楚列出资料支持的各个测试代号。',
    businessPrompt:'查询：{{question}}\n编号资料：{{context}}',changeNote:'跨库授权合成验证'})).json();
  await change(owner,'post',qa+'/publish',{version:template.version});
  assert.equal((await get(editor,`/api/search/fulltext?q=${code}&mode=exact&libraryIds=${a},${b}`)).total,2);
  assert.equal((await get(editor,`/api/search/fulltext?q=${code}&mode=exact`)).total,3);
  passed('全部与指定多库的搜索结果在后端分别计算');

  const page=await openUi(editorName,password);
  const errors=[];
  page.on('pageerror',e=>errors.push(e.message));
  await page.getByRole('button',{name:'账号菜单',exact:true}).waitFor();
  const nav=page.getByRole('navigation',{name:'主导航'});
  await nav.getByRole('button',{name:'搜索资料',exact:true}).click();
  const search=page.getByRole('combobox',{name:'搜索知识库',exact:true});
  async function select(control,label) {
    await control.focus();
    if(!(await page.locator('.ant-select-dropdown:visible').count())) await control.press('ArrowDown');
    await page.locator('.ant-select-dropdown:visible').getByText(label,{exact:true}).click();
  }
  await select(search,'提醒策略验证库');
  await select(search,'获准测试库 B');
  await search.press('Escape');
  await page.getByLabel('搜索关键词',{exact:true}).fill(code);
  await page.getByRole('button',{name:'搜索',exact:true}).click();
  await page.getByRole('article',{name:names[0],exact:true}).waitFor();
  await page.getByRole('article',{name:names[1],exact:true}).waitFor();
  assert.equal(await page.getByRole('article',{name:names[2],exact:true}).count(),0);
  passed('资料搜索页直接多选两个库并过滤结果');

  await nav.getByRole('button',{name:'知识问答',exact:true}).click();
  const picker=page.getByRole('combobox',{name:'新会话的知识库',exact:true});
  await picker.waitFor();
  await page.getByRole('button',{name:'新建会话',exact:true}).click();
  await page.getByLabel('问题或检索关键词').fill(code);
  const response=page.waitForResponse(r=>/\/api\/conversations\/\d+\/turns$/.test(r.url())&&r.request().method()==='POST',{timeout:40000});
  await page.getByRole('button',{name:'发送问题'}).click();
  const answered=await response;
  assert.equal(answered.status(),200);
  const detail=await answered.json(), turn=detail.turns[0];
  assert.deepEqual(turn.answerScope.searchedLibraries,[a,b,c]);
  assert.deepEqual(turn.answerScope.modelLibraries,[a,b]);
  assert.deepEqual(turn.answerScope.matches.map(x=>x.documentId).sort((x,y)=>x-y),documents);
  assert.ok(turn.answer.includes(values[0]) && turn.answer.includes(values[1]),'both approved synthetic excerpts must be used');
  assert.ok(!turn.answer.includes(values[2]));
  assert.deepEqual(turn.evidence.map(x=>x.documentId).sort((x,y)=>x-y),documents.slice(0,2));
  await page.getByText('本轮查询范围与检索结果',{exact:true}).click();
  await page.getByText(names[2],{exact:true}).waitFor();
  await page.screenshot({path:path.join(root,'docs/evidence/scoped-answer-desktop.png'),animations:'disabled'});
  passed('默认全库问答保留站内命中，真实模型只用两个获准库且返回两条可核对引用');

  const offTopic='请写一首关于海洋的诗';
  await publish(a,offTopic,'这是文档标题测试样本。');
  const refusal=await (await change(editor,'post',`/api/conversations/${detail.conversation.id}/turns`,{
    version:detail.conversation.version,requestId:randomUUID(),question:offTopic
  })).json();
  const refused=refusal.turns.at(-1);
  assert.equal(refused.prompt.source,'PUBLISHED');
  assert.ok(refused.answer.includes('资料无法支持'));
  assert.equal(refused.evidence.length,0);
  passed('真实模型即便检索到同标题资料，也对库外的写诗请求拒答');

  const memberId=editorId;
  const deletion=await editor.context.get(`/api/conversations/${detail.conversation.id}`);
  assert.equal(deletion.status(),200);
  const revoked=await owner.context.delete(`/api/libraries/${b}/members/${memberId}`,{headers:owner.headers});
  assert.ok(revoked.ok());
  const hidden=(await get(editor,`/api/conversations/${detail.conversation.id}`)).turns[0];
  assert.ok(hidden.answer.includes('隐藏'));
  assert.deepEqual(hidden.answerScope.modelLibraries,[a]);
  assert.ok(hidden.answerScope.matches.every(x=>x.documentId!==documents[1]));
  assert.deepEqual(errors,[]);
  passed('撤回一库权限后，历史答案隐藏且被撤权库退出范围和结果');
  report('scoped-answer',{engine:settings['knowledge.answer.model']});
}

run(main,'scoped-answer');
