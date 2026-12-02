// Execute each original case against a freshly reset schema, not a shared mutable scenario.
const {fs,path,root,assert,password,login,get,change,until,setup,upload,openUi,passed,report,run}=require('./governance-e2e-support.cjs');
const {execFileSync}=require('child_process');const crypto=require('crypto');
const number=Number(process.env.RECYCLE_ACCEPTANCE_CASE);assert.ok([1,2,3].includes(number),'Select original case 1/2/3');
async function choose(page,label,text){const input=page.getByRole('combobox',{name:label,exact:true});await page.locator('.ant-select').filter({has:input}).click();await page.locator('.ant-select-dropdown:visible').getByText(text,{exact:true}).click();}
async function main(){
 const {owner,editor,editorId,library}=await setup('recycle_acceptance_'+number);
 const ownerId=(await get(owner,'/api/auth/me')).id;
 const auditorName='qa_lifecycle_auditor';await change(owner,'post','/api/admin/users',{username:auditorName,displayName:'独立审计员',password});
 const auditorId=(await get(owner,'/api/admin/users')).find(u=>u.username===auditorName).id;
 const auditor=await login(auditorName,password);
 const document=await upload(editor,owner,library,number===2?'冻结验收资料':'回收验收资料');const route=`/api/documents/${document}`;
 await change(owner,'put',route+'/access',{version:(await get(owner,route)).version,restricted:true,userIds:[ownerId,editorId]});
 const errors=[];const adminPage=await openUi();adminPage.on('pageerror',e=>errors.push(e.message));
 await adminPage.getByText('管理与更多',{exact:true}).click();
 // The audit duty is assigned through the real account-management UI.
 await adminPage.getByRole('navigation',{name:'主导航'}).getByRole('button',{name:'账号管理',exact:true}).click();
 await adminPage.getByRole('row').filter({hasText:auditorName}).getByRole('button',{name:'审计权限',exact:true}).click();
 const grant=adminPage.getByRole('dialog',{name:'审计权限 · 独立审计员',exact:true});
 await choose(adminPage,'可审计的知识库',`提醒策略验证库（${library}）`);await grant.locator('.ant-modal-title').click();
 if(number===1){
  await change(owner,'put',`/api/admin/users/${auditorId}/audit-access`,{version:0,libraryIds:[]});
  await grant.getByRole('button',{name:'保存审计权限',exact:true}).click();
  await grant.getByText('审计权限已在其他窗口变更，请重新加载后编辑',{exact:true}).waitFor();
  await grant.getByRole('button',{name:'重新加载',exact:true}).click();await adminPage.getByRole('dialog',{name:'放弃当前修改并加载最新权限？',exact:true}).getByRole('button',{name:'重新加载权限',exact:true}).click();
  await grant.getByText('审计权限已在其他窗口变更，请重新加载后编辑',{exact:true}).waitFor({state:'hidden'});
  await choose(adminPage,'可审计的知识库',`提醒策略验证库（${library}）`);await grant.locator('.ant-modal-title').click();
  passed('并发变更后网页保存409保留草稿，显式确认重新加载再编辑，不覆盖其他窗口权限');
 }
 await grant.getByRole('button',{name:'保存审计权限',exact:true}).click();await grant.waitFor({state:'hidden'});
 assert.equal((await get(auditor,'/api/auth/me')).auditReader,true);
 for(const suffix of ['', '/versions']) assert.equal((await auditor.context.get(route+suffix)).status(),404);
 assert.equal((await auditor.context.get('/api/admin/audit')).status(),403);
 assert.equal((await auditor.context.post(route+'/preview?revision=1',{headers:auditor.headers})).status(),404);
 assert.equal((await auditor.context.post(route+'/restore',{headers:auditor.headers,data:{version:0}})).status(),404);
 passed('网页授予可叠加的库范围审计权限；审计员可用现有会话读取权限，但不能读正文、历史、原件、全局审计或管理资料');
 const page=await openUi(auditorName,password);page.on('pageerror',e=>errors.push(e.message));
 await page.getByText('管理与更多',{exact:true}).click();
 await page.getByRole('navigation',{name:'主导航'}).getByRole('button',{name:'操作审计',exact:true}).click();
 let citation,note,chat;
 if(number===1){
  chat=await (await change(owner,'post','/api/conversations',{libraryId:library,title:'回收来源核验'})).json();
  const result=await (await change(owner,'post',`/api/conversations/${chat.id}/turns`,{version:0,requestId:crypto.randomUUID(),question:'回收'})).json();
  const turn=result.turns[0],i=turn.evidence.findIndex(e=>e.documentId===document);assert.ok(i>=0);citation=`/api/conversations/${chat.id}/turns/${turn.id}/citations/${i}`;
  note=await (await change(owner,'post',`/api/conversations/${chat.id}/turns/${turn.id}/note`,{version:1})).json();
  assert.ok((await get(owner,'/api/notes')).some(n=>n.id===note.id&&n.accessible!==false));
 }
 if(number===2) await change(owner,'post',route+'/retention-hold',{version:0,active:true,reason:'企业审计 <b>冻结保留</b>，禁止销毁'});
 await change(owner,'delete',route+'?version='+(await get(owner,route)).version);
 for(const actor of [owner,editor]){
  for(const suffix of ['', '/versions','/versions/1/source']) assert.equal((await actor.context.get(route+suffix)).status(),404);
  assert.equal((await actor.context.post(route+'/download',{headers:actor.headers})).status(),404);
  assert.equal((await actor.context.post(route+'/preview?revision=1',{headers:actor.headers})).status(),404);
  assert.equal((await get(actor,`/api/search/fulltext?libraryId=${library}&q=${encodeURIComponent(number===2?'冻结':'回收')}&mode=exact`)).total,0);
 }
 if(number===1){
  assert.equal((await owner.context.get(citation)).status(),404);
  const deletedNote=(await get(owner,'/api/notes')).find(n=>n.id===note.id);assert.ok(!deletedNote || deletedNote.restricted===true,'source-bound note must hide deleted content');
  const excludedName='qa_excluded_reader';await change(owner,'post','/api/admin/users',{username:excludedName,displayName:'不在白名单的读者',password});
  const excludedId=(await get(owner,'/api/admin/users')).find(u=>u.username===excludedName).id;
  await change(owner,'put',`/api/libraries/${library}/members`,{userId:excludedId,role:'READER',canDownload:true});const excluded=await login(excludedName,password);
  await adminPage.getByRole('navigation',{name:'主导航'}).getByRole('button',{name:'知识库',exact:true}).click();await adminPage.getByRole('button',{name:/提醒策略验证库/}).click();
  await adminPage.getByRole('button',{name:'知识库设置',exact:true}).hover();await adminPage.getByRole('menuitem',{name:'资料回收站',exact:true}).click();
  const bin=adminPage.getByRole('dialog',{name:'资料回收站',exact:true});await bin.getByRole('row').filter({hasText:'回收验收资料'}).getByRole('button',{name:'保留与恢复',exact:true}).click();
  const review=adminPage.getByRole('dialog',{name:'保留与恢复核对',exact:true});await review.getByRole('button',{name:'恢复这份资料',exact:true}).click();await review.waitFor({state:'hidden'});
  const restored=await get(editor,route);assert.equal(restored.restricted,true);assert.equal(restored.content,'回收验收资料正文');
  const acl=await get(owner,route+'/access');assert.deepEqual(acl.userIds.sort((a,b)=>a-b),[ownerId,editorId].sort((a,b)=>a-b));
  assert.equal((await excluded.context.get(route)).status(),404);assert.equal((await auditor.context.get(route)).status(),404);
  assert.equal((await get(editor,`/api/search/fulltext?libraryId=${library}&q=${encodeURIComponent('回收')}&mode=exact`)).total,1);
  assert.equal((await get(excluded,`/api/search/fulltext?libraryId=${library}&q=${encodeURIComponent('回收')}&mode=exact`)).total,0);
  assert.deepEqual(await (await editor.context.post(route+'/download',{headers:editor.headers})).body(),Buffer.from('回收验收资料正文'));
  // Deletion/restoration advances the authorization snapshot version. Old quotes stay invalid;
  // restored content can be retrieved into new evidence under current ACL, not silently reauthorized.
  assert.equal((await get(owner,'/api/notes')).find(n=>n.id===note.id).restricted,true);assert.equal((await owner.context.get(citation)).status(),404);
  const fresh=await (await change(owner,'post','/api/conversations',{libraryId:library,title:'恢复后重新检索'})).json();
  const freshAnswer=await (await change(owner,'post',`/api/conversations/${fresh.id}/turns`,{version:0,requestId:crypto.randomUUID(),question:'回收'})).json();
  assert.ok(freshAnswer.turns[0].evidence.some(e=>e.documentId===document));
  await until(async()=>await page.getByText('恢复资料',{exact:true}).count()>0,'restoration audited');
  passed('TC-030-01：删除后正文／原件／版本／检索／历史引用／派生笔记隐藏；网页恢复重新提供原件与索引并保持原ACL，库内非白名单和审计员仍不能读取');

 }
 if(number===2){
  execFileSync('py',['-3.13',path.join(root,'tools/age-recycle-fixture.py'),'--document',String(document)],{cwd:root,stdio:'pipe'});
  const preview=await get(owner,route+'/purge-preview');assert.equal(preview.eligible,false);
  assert.equal((await owner.context.post(route+'/purge',{headers:owner.headers,data:{documentVersion:preview.documentVersion,holdVersion:preview.holdVersion,fingerprint:preview.fingerprint,confirmation:preview.title,reason:'测试冻结阻止销毁',requestId:crypto.randomUUID()}})).status(),409);
  await choose(page,'审计记录类型','保留冻结');await page.getByRole('row').filter({hasText:'冻结阻止销毁'}).getByRole('button',{name:'查看原因',exact:true}).click();
  const detail=page.getByRole('dialog',{name:'冻结审计详情',exact:true});await detail.getByText('企业审计 <b>冻结保留</b>，禁止销毁',{exact:true}).waitFor();
  assert.equal(await detail.locator('b').count(),0);assert.ok((await detail.innerText()).includes('admin'));
  const records=await get(auditor,`/api/audit/libraries/${library}/events?kind=retention`);const blocked=records.items.find(e=>e.action==='PURGE_BLOCKED');assert.equal(blocked.actor,'admin');assert.equal(blocked.reason,'企业审计 <b>冻结保留</b>，禁止销毁');
  await page.screenshot({path:path.join(root,'docs/evidence/recycle-acceptance-2-desktop.png'),fullPage:true,animations:'disabled'});
  await page.setViewportSize({width:390,height:844});await until(async()=>{const b=await detail.boundingBox();return b&&b.x>=-.5&&b.x+b.width<=390.5;},'mobile audit drawer');
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth+1),false);
  await page.screenshot({path:path.join(root,'docs/evidence/recycle-acceptance-2-mobile.png'),fullPage:true,animations:'disabled'});
  passed('TC-030-02：已回收31天的冻结资料永久删除仍被409阻止；独立审计员可见持久冻结原因和操作人，原因按文本展示，手机无溢出');
 }
 if(number===3){
  const concurrency=JSON.parse(fs.readFileSync(path.join(root,'docs/evidence/recycle-concurrency-mysql.json'),'utf8'));
  assert.equal(concurrency.formalCase,'TC-030-03');assert.equal(concurrency.passed,true);
  assert.equal(concurrency.engine,'mysql');assert.equal(concurrency.testSourceSha256,crypto.createHash('sha256').update(fs.readFileSync(path.join(root,'backend/src/test/java/cn/zhixu/knowledge/RecycleAcceptanceTest.java'))).digest('hex'));
  const input=await openUi();await input.getByRole('navigation',{name:'主导航'}).getByRole('button',{name:'搜索资料',exact:true}).click();
  await input.getByPlaceholder('输入文档标题或正文关键词').fill('回收验收');await input.getByRole('button',{name:/^搜\s*索$/}).click();await input.getByText('找到 0 份资料',{exact:true}).waitFor();
  await input.screenshot({path:path.join(root,'docs/evidence/recycle-acceptance-3-search.png'),fullPage:true,animations:'disabled'});
  await page.getByText('移入回收站',{exact:true}).waitFor();
  passed('TC-030-03：独立MySQL实际删除事务与排队重建竞态通过，后续20次应用重建和查询无复活；网页搜索零结果且审计记录存在');
 }
 if(number!==2)await page.screenshot({path:path.join(root,`docs/evidence/recycle-acceptance-${number}-desktop.png`),fullPage:true,animations:'disabled'});
 // Revoke using the same live session. Cached table and open detail must both hide.
 const policy=await get(owner,`/api/admin/users/${auditorId}/audit-access`);await change(owner,'put',`/api/admin/users/${auditorId}/audit-access`,{version:policy.version,libraryIds:[]});
 assert.equal((await auditor.context.get(`/api/audit/libraries/${library}/events?kind=retention`)).status(),404);
 await until(async()=>await page.getByText('审计记录暂不可用，内容已隐藏',{exact:true}).count()>0 || await page.getByText('暂无审计范围，请联系管理员在账号管理中分配审计权限',{exact:true}).isVisible(),'audit contents hidden after revocation');
 assert.equal(await page.getByRole('row').filter({hasText:number===2?'冻结阻止销毁':'移入回收站'}).count(),0);
 if(number===2)assert.equal(await page.getByText('企业审计 <b>冻结保留</b>，禁止销毁',{exact:true}).count(),0);
 assert.deepEqual(errors,[]);passed('同会话撤销库审计范围后，后端拒绝访问，页面表格和已打开详情同步隐藏，无未处理浏览器异常');
 report('recycle-acceptance-'+number,{formalCase:`TC-030-0${number}`,isolatedInitialSnapshot:true,requirements:['REQ-030'],model:number===1?'mock-v1; authorization only':'not called',concurrencySupplement:number===3?'recycle-concurrency-mysql.json':null,browserErrors:errors.length});
}
run(main,'recycle-acceptance-'+number);
