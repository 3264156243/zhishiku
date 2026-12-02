const { fs, path, root, assert, setup, openUi, get, change, until, password, passed, report, run } = require('./governance-e2e-support.cjs');
const { spawn } = require('node:child_process');
const number = Number(process.env.PARSE_ACCEPTANCE_CASE);
assert.ok([1,2,3].includes(number), 'PARSE_ACCEPTANCE_CASE must select one independently reset case');
let restarted;
async function main() {
  const { owner, editor, editorId, editorName, library } = await setup('parse_pages');
  const page = await openUi(editorName, password);
  const errors = []; page.on('pageerror', e => { errors.push(e.message); console.error('Browser error: ' + e.message); });
  const filename = number === 1 ? '三页完整.pdf' : '损坏第二页.pdf';
  const file = path.join(root, '.local/parser-fixtures', filename);
  const list = () => get(editor, `/api/libraries/${library}/documents`);
  const nav = label => page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: label, exact: true });
  const deadline = async (predicate, label, seconds=50) => {
    const end=Date.now()+seconds*1000;
    while(Date.now()<end){if(await predicate())return;await new Promise(r=>setTimeout(r,150));}
    throw new Error('Timed out: '+label);
  };
  await nav('知识库').click(); await page.getByRole('button', { name: /提醒策略验证库/ }).click();
  await page.getByRole('button', { name: '导入资料', exact: true }).click();
  const importing=page.getByRole('dialog',{name:'导入资料',exact:true});
  await importing.locator('input[type=file]').first().setInputFiles(file);
  let document, task;
  await deadline(async()=>{document=(await list())[0]; if(!document)return false; task=(await get(editor,'/api/tasks')).find(t=>t.documentId===document.id);return task?.state===(number===1?'SUCCEEDED':'FAILED');},'terminal parse state');
  await importing.locator('.ant-drawer-close').click(); await importing.waitFor({state:'hidden'});
  assert.equal(task.maxAttempts,4);
  if(number===3){
    assert.equal(task.attempts,4);
    const audit=await get(owner,'/api/admin/audit');
    const events=audit.filter(e=>e.resourceType==='DOCUMENT'&&e.resourceId===String(document.id));
    assert.equal(events.filter(e=>e.action==='PARSE_RETRY_WAIT').length,3);
    assert.equal(events.filter(e=>e.action==='PARSE_FAILED').length,1);
    passed('处理服务停机触发四次真实尝试，最多三次自动重试后停止');
    restarted=spawn(path.join(root,'processor/.venv/Scripts/python.exe'),[path.join(root,'processor/run_server.py'),'--port','8089'],{cwd:path.join(root,'processor'),windowsHide:true,stdio:'ignore'});
    const probe = await require(process.env.PLAYWRIGHT_MODULE||'playwright').request.newContext();
    try{await deadline(async()=>{try{return(await probe.get('http://127.0.0.1:8089/health',{timeout:1000})).status()===401;}catch{return false;}},'restarted isolated processor',20);}finally{await probe.dispose();}
  }
  await nav('处理任务').click();
  const row=page.locator(`tr[data-row-key="${task.id}"]`);
  if(number===3){
    const previous=task.version;
    await row.getByRole('button',{name:'重新处理',exact:true}).click();
    await deadline(async()=>{task=(await get(editor,'/api/tasks')).find(t=>t.id===task.id);return task.version>previous&&task.state==='FAILED'&&task.hasReport;},'manual retry with real parser');
    assert.equal(task.attempts,1);
    const audit=await get(owner,'/api/admin/audit');
    assert.equal(audit.filter(e=>e.action==='PARSE_RETRIED'&&e.resourceId===String(document.id)).length,1);
    assert.equal((await get(editor,`/api/documents/${document.id}`)).status,'DRAFT');
    passed('恢复真实处理服务后从网页人工重跑，单独记录且未自动发布');
  }
  await row.getByRole('button',{name:'处理报告',exact:true}).click();
  const drawer=page.getByRole('dialog',{name:'解析处理报告',exact:true});
  const result=await get(editor,`/api/tasks/${task.id}/report`);
  assert.deepEqual(result.pages.map(p=>p.state),number===1?['TEXT','NO_TEXT','TEXT']:['TEXT','FAILED','TEXT']);
  await drawer.getByRole('cell',{name:'第2页',exact:true}).waitFor();
  if(number!==1){
    await drawer.getByText('部分页面处理成功',{exact:true}).waitFor();
    await drawer.getByRole('button',{name:'只看失败页',exact:true}).click();
    assert.equal(await drawer.locator('tbody tr[data-row-key]').count(),1);
    await drawer.getByRole('cell',{name:'第2页',exact:true}).waitFor();
    const current=await get(editor,`/api/documents/${document.id}`);
    assert.equal(current.parseState,'FAILED');assert.equal(current.content,'');
    assert.equal((await editor.context.post(`/api/documents/${document.id}/transition`,{headers:editor.headers,data:{action:'submit',version:current.version}})).status(),409);
    assert.equal((await get(editor,`/api/search/fulltext?libraryId=${library}&q=Travel`)).total,0);
    passed('真实三页PDF的第二页损坏被明确定位，第一及第三页不丢失检查，禁止不完整资料送审和检索');
  } else {
    passed('真实三页PDF按页报告文字与空白页，成功状态和原件页码一致');
  }
  await page.screenshot({path:path.join(root,`docs/evidence/parse-pages-${number}-desktop.png`),fullPage:true,animations:'disabled'});
  if(number===2){
    await page.setViewportSize({width:390,height:844});
    await until(async()=>{const b=await drawer.boundingBox();return b&&Math.abs(b.x)<1&&b.x+b.width<=391;},'mobile report bounds');
    await page.screenshot({path:path.join(root,'docs/evidence/parse-pages-mobile.png'),fullPage:true,animations:'disabled'});
  }
  await drawer.locator('.ant-drawer-close').click();await drawer.waitFor({state:'hidden'});
  const notice=(await get(editor,'/api/workspace/signals')).items.find(n=>n.kind==='PARSE_RESULT'&&n.documentId===document.id);
  assert.ok(notice);assert.equal(notice.read,false);
  await page.getByRole('button',{name:/^通知/}).click();
  const inbox=page.getByRole('dialog',{name:'通知',exact:true});
  await inbox.getByText('解析结果',{exact:true}).waitFor();
  await inbox.getByRole('listitem').filter({hasText:filename.slice(0,-4)}).getByRole('button',{name:/^查\s*看$/}).click();
  const reader=page.getByRole('main',{name:'资料阅读器',exact:true});await reader.waitFor();
  await deadline(async()=> (await get(editor,'/api/workspace/signals')).items.find(n=>n.key===notice.key)?.read,'notification acknowledgement');
  passed('解析终态进入站内通知，查看资料后已读，通知与当前权限一致');
  if(number===1){
    await reader.getByRole('button',{name:'提交审核',exact:true}).click();
    await deadline(async()=> (await get(editor,`/api/documents/${document.id}`)).status==='PENDING','submit for independent review');
    const pending=await get(owner,`/api/documents/${document.id}`);
    await change(owner,'post',`/api/documents/${document.id}/transition`,{action:'approve',version:pending.version});
    await reader.getByRole('button',{name:'返回资料列表',exact:true}).click();
    await nav('搜索资料').click();await page.getByLabel('搜索关键词',{exact:true}).fill('Travel');
    await page.getByRole('region',{name:'资料搜索'}).getByRole('button',{name:'搜索',exact:true}).click();
    await page.locator('.search-result').getByRole('button',{name:'三页完整',exact:true}).waitFor();
    passed('成功解析后经网页送审与独立审核，正式正文可从搜索找到');
  }
  if(number===2){
    await reader.getByRole('button',{name:'处理报告',exact:true}).click();
    const readerReport=page.getByRole('dialog',{name:'解析处理报告',exact:true});
    await readerReport.getByRole('cell',{name:'第2页',exact:true}).waitFor();
    await change(owner,'delete',`/api/libraries/${library}/members/${editorId}`);
    await deadline(async()=>!(await readerReport.isVisible()) || await readerReport.getByText('处理报告暂不可用，资料状态或权限可能已变化',{exact:true}).isVisible(),'report hidden after revocation',10);
    assert.equal(await readerReport.getByRole('cell',{name:'第2页',exact:true}).count(),0);
    assert.equal((await editor.context.get(`/api/tasks/${task.id}/report`)).status(),404);
    assert.ok(!(await get(editor,'/api/workspace/signals')).items.some(n=>n.key===notice.key));
    passed('撤销库权限后已打开页级报告隐藏，接口与通知同步失去访问');
  }
  assert.deepEqual(errors,[]);
  report(`parse-pages-${number}`,{formalCase:`TC-025-0${number}`,isolatedInitialSnapshot:true,realPdfFixture:filename,browserErrors:0,model:'No model used',automaticAttemptLimit:4});
}
run(async()=>{try{await main();}finally{if(restarted&&!restarted.killed)restarted.kill();}},`parse-pages-${number}`);
