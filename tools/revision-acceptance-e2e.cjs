// Each original case runs with a freshly reset isolated schema via run-e2e.ps1.
const {fs,path,root,assert,password,get,change,until,setup,openUi,passed,report,run}=require('./governance-e2e-support.cjs');
const crypto=require('crypto');
const number=Number(process.env.REVISION_ACCEPTANCE_CASE);
assert.ok([1,2,3].includes(number),'Select original case 1/2/3 explicitly');
const initial='报销制度\n报销金额100元\n', revised='报销制度\n报销金额200元\n';
async function main(){
  const {owner,editor,editorName,library}=await setup('revision_acceptance_'+number);
  const response=await editor.context.post(`/api/libraries/${library}/documents`,{headers:editor.headers,multipart:{file:{name:'报销制度.txt',mimeType:'text/plain',buffer:Buffer.from(initial)}}});
  assert.equal(response.status(),200);const id=(await response.json()).id, route=`/api/documents/${id}`;
  await change(editor,'post',route+'/transition',{version:0,action:'submit'});await change(owner,'post',route+'/transition',{version:1,action:'approve'});
  const version=async n=>(await get(editor,route+'/versions')).find(v=>v.number===n);
  async function create(body,name='报销修订.txt'){
    const current=await get(editor,route);
    const res=await editor.context.post(route+'/versions',{headers:editor.headers,multipart:{currentVersion:String(current.version),note:'原用例独立快照',file:{name,mimeType:'application/octet-stream',buffer:body}}});
    assert.equal(res.status(),200);return (await res.json()).number;
  }
  async function publish(n){
    await change(editor,'post',`${route}/versions/${n}/transition`,{version:(await version(n)).version,action:'submit'});
    const pending=await version(n);
    assert.equal((await editor.context.post(`${route}/versions/${n}/transition`,{headers:editor.headers,data:{version:pending.version,action:'approve'}})).status(),403);
    await change(owner,'post',`${route}/versions/${n}/transition`,{version:pending.version,action:'approve'});
  }
  const page=await openUi(editorName,password), errors=[];page.on('pageerror',e=>errors.push(e.message));
  const nav=page.getByRole('navigation',{name:'主导航'});
  await nav.getByRole('button',{name:'知识库',exact:true}).click();await page.getByRole('button',{name:/提醒策略验证库/}).click();await page.getByRole('button',{name:'报销制度',exact:true}).click();
  const reader=page.getByRole('main',{name:'资料阅读器',exact:true});await reader.getByRole('button',{name:'更多操作',exact:true}).click();
  const manage=page.getByRole('dialog',{name:'资料管理',exact:true});await manage.getByRole('button',{name:'内容版本',exact:true}).click();
  const versions=page.getByRole('dialog',{name:'内容版本',exact:true});
  if(number===1){
    await versions.getByRole('button',{name:'开始编辑',exact:true}).click();
    await versions.getByText('当前窗口正在编辑',{exact:true}).waitFor();
    await versions.locator('input[type=file]').setInputFiles({name:'报销修订.txt',mimeType:'text/plain',buffer:Buffer.from(revised)});
    await until(async()=>!!(await version(2)),'UI revision created');
    await versions.getByRole('button',{name:'修订送审',exact:true}).click();
    await until(async()=>(await version(2)).state==='PENDING','V2 pending');
    await change(owner,'post',route+'/versions/2/transition',{version:(await version(2)).version,action:'approve'});
    await until(async()=>!(await versions.getByRole('button',{name:'上传文件修订',exact:true}).isDisabled()),'V2 publication refreshed');
    await versions.getByRole('combobox',{name:'对照版本',exact:true}).click();
    for(const n of [1,2])await page.locator('.ant-select-item-option').filter({hasText:`V${n} · 已发布`}).click();
    await versions.locator('.ant-modal-title').click();await versions.getByRole('button',{name:'对照查看',exact:true}).click();
    const comparison=page.getByRole('dialog',{name:'版本内容对照',exact:true});
    await comparison.getByRole('table',{name:'逐行差异',exact:true}).waitFor();
    assert.ok((await comparison.innerText()).includes('100'));assert.ok((await comparison.innerText()).includes('200'));
    await page.screenshot({path:path.join(root,'docs/evidence/revision-acceptance-diff.png'),fullPage:true,animations:'disabled'});
    await comparison.locator('.ant-modal-close').click();await comparison.waitFor({state:'hidden'});
    const v1row=versions.getByRole('row').filter({has:page.getByRole('button',{name:'V1',exact:true})});
    const restoredResponse=page.waitForResponse(r=>r.url().endsWith(route+'/versions/1/restore')&&r.request().method()==='POST');
    await v1row.getByRole('button',{name:'恢复为草稿',exact:true}).click();await page.locator('.ant-popconfirm:visible .ant-btn-primary').click();
    const restoredResult=await restoredResponse;assert.equal(restoredResult.status(),200,await restoredResult.text());
    await until(async()=>!!(await version(3)),'V3 recovery draft');assert.equal((await get(editor,route)).content,revised);
    await versions.getByRole('button',{name:'修订送审',exact:true}).click();await until(async()=>(await version(3)).state==='PENDING','V3 submit');
    await change(owner,'post',route+'/versions/3/transition',{version:(await version(3)).version,action:'approve'});
  } else {
    assert.equal(await create(Buffer.from(revised)),2);await publish(2);
  }
  if(number===2){
    assert.equal(await create(fs.readFileSync(path.join(root,'.local/parser-fixtures/修订中断.pdf')),'中断解析.pdf'),3);
    await until(async()=>(await version(3)).parseState==='RUNNING','real revision parser running');
    const processorPid=Number(process.env.ZHIXU_REVISION_PROCESSOR_PID);assert.ok(Number.isInteger(processorPid)&&processorPid>0,'Owned isolated processor PID required');
    process.kill(processorPid);
    await until(async()=>['RETRY_WAIT','FAILED'].includes((await version(3)).parseState),'parser outage recorded');
    const interrupted=await version(3);
    assert.equal((await get(editor,route)).content,revised);assert.equal((await get(editor,route)).contentRevision,2);
    assert.deepEqual(await (await editor.context.post(route+'/versions/2/download',{headers:editor.headers})).body(),Buffer.from(revised));
    assert.equal((await get(editor,`/api/search/fulltext?libraryId=${library}&q=200&mode=exact`)).total,1);
    assert.equal((await get(editor,`/api/search/fulltext?libraryId=${library}&q=100&mode=exact`)).total,0);
    assert.equal((await editor.context.get(route+'/versions/3/source')).status(),409);
    assert.equal((await editor.context.post(route+'/versions/3/transition',{headers:editor.headers,data:{version:interrupted.version,action:'submit'}})).status(),409);
    await until(async()=> (await versions.innerText()).includes('等待重试')||(await versions.innerText()).includes('处理失败'),'visible revision failure state');
    await page.screenshot({path:path.join(root,'docs/evidence/revision-acceptance-interrupted.png'),fullPage:true,animations:'disabled'});
    // A user may cancel the interrupted task without changing the published source.
    let cancelled=false;
    for(let i=0;i<10&&!cancelled;i++){
      const v=await version(3);const r=await editor.context.post(`/api/tasks/${v.taskId}/cancel`,{headers:editor.headers,data:{version:v.taskVersion}});
      cancelled=r.ok();if(!cancelled){assert.equal(r.status(),409);await new Promise(r=>setTimeout(r,200));}
    }
    assert.ok(cancelled);assert.equal((await get(editor,route)).content,revised);
    passed('TC-027-02：V3扫描PDF进入真实解析后中断隔离服务，V3不可发布，V2正文／原件／内容版本保持可用，取消可恢复操作');
  }
  if(number===3){
    const conversation=await (await change(owner,'post','/api/conversations',{libraryId:library,title:'历史V2引用验证'})).json();
    const detail=await (await change(owner,'post',`/api/conversations/${conversation.id}/turns`,{version:0,requestId:crypto.randomUUID(),question:'报销金额'})).json();
    const turn=detail.turns.at(-1), index=turn.evidence.findIndex(e=>e.documentId===id);assert.ok(index>=0);
    const citation=`/api/conversations/${conversation.id}/turns/${turn.id}/citations/${index}`;
    assert.equal((await get(owner,citation)).document.contentRevision,2);
    const chat=await openUi();chat.on('pageerror',e=>errors.push(e.message));await chat.getByRole('navigation',{name:'主导航'}).getByRole('button',{name:'知识问答',exact:true}).click();
    await chat.getByRole('button',{name:'历史V2引用验证',exact:true}).click();
    await chat.getByRole('button',{name:'报销制度',exact:true}).click();
    const citationReader=chat.getByRole('dialog',{name:'引用原文',exact:true});await citationReader.getByText(/内容版本 V2/).waitFor();
    assert.ok((await citationReader.innerText()).includes('200'));
    const restored=await (await change(editor,'post',route+'/versions/1/restore',{currentVersion:(await get(editor,route)).version})).json();assert.equal(restored.number,3);await publish(3);
    assert.equal((await owner.context.get(citation)).status(),404);
    // Parent conversation polling can unmount the citation drawer before its own recheck.
    await until(async()=>!(await citationReader.isVisible())||await citationReader.getByText('引用原文暂不可用，内容已隐藏',{exact:true}).isVisible(),'old citation masked or closed');
    if(await citationReader.isVisible()){
      assert.equal(await citationReader.locator('.document-content,.parsed-content').count(),0);
      assert.ok(!(await citationReader.innerText()).includes('100元'));assert.ok(!(await citationReader.innerText()).includes('200元'));
      await citationReader.locator('.ant-drawer-close').click();await citationReader.waitFor({state:'hidden'});
    }
    await chat.getByText('来源当前不可用，摘录已隐藏。',{exact:true}).waitFor();
    assert.equal((await get(owner,route+'/versions/2/source')).content,revised);
    await chat.screenshot({path:path.join(root,'docs/evidence/revision-acceptance-old-citation.png'),fullPage:true,animations:'disabled'});
    passed('TC-027-03：旧会话V2引用在回滚后明确不可用、隐藏摘录，不把V3作为V2；历史V2仍可单独读取');
  }
  if(number!==2){
    const all=await get(editor,route+'/versions');assert.deepEqual(all.map(v=>v.number),[3,2,1]);
    assert.equal((await get(editor,route)).content,initial);assert.equal((await get(editor,route)).contentRevision,3);
    assert.equal((await get(editor,route+'/versions/2/source')).content,revised);
    assert.deepEqual(await (await editor.context.post(route+'/versions/1/download',{headers:editor.headers})).body(),Buffer.from(initial));
    assert.deepEqual(await (await editor.context.post(route+'/versions/3/download',{headers:editor.headers})).body(),Buffer.from(initial));
    const oldSearch=await get(editor,`/api/search/fulltext?libraryId=${library}&q=200&mode=exact`);
    assert.equal(oldSearch.total,0);
    const search=await get(editor,`/api/search/fulltext?libraryId=${library}&q=100&mode=exact`);assert.equal(search.total,1);
    const c=await (await change(owner,'post','/api/conversations',{libraryId:library,title:'当前V3引用'})).json();
    const answer=await (await change(owner,'post',`/api/conversations/${c.id}/turns`,{version:0,requestId:crypto.randomUUID(),question:'报销金额'})).json();
    const turn=answer.turns.at(-1),i=turn.evidence.findIndex(e=>e.documentId===id);assert.ok(i>=0);
    const current=await get(owner,`/api/conversations/${c.id}/turns/${turn.id}/citations/${i}`);assert.equal(current.document.contentRevision,3);assert.equal(current.document.content,initial);
    if(number===1)passed('TC-027-01：网页上传V2、对照100／200、回滚V1生成V3并独立审核，V1／V2保留，索引与新引用均为V3');
  }
  assert.deepEqual(errors,[]);passed('独立初始快照，网页流程无未处理异常；模型使用mock，仅核对引用版本与检索数据一致性');
  report('revision-acceptance-'+number,{formalCase:`TC-027-0${number}`,isolatedInitialSnapshot:true,fixture:'V1=100; V2=200',model:'mock-v1',processorInterruption:number===2,requirements:['REQ-027']});
}
run(main,'revision-acceptance-'+number);
