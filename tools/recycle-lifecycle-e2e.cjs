const {fs,path,root,config,assert,get,change,until,setup,upload,openUi,passed,report,run}=require('./governance-e2e-support.cjs');
const {execFileSync}=require('child_process');
async function main(){
  const {owner,editor,editorId,library}=await setup('recycle_lifecycle');
  const ownerId=(await get(owner,'/api/admin/users')).find(u=>u.username==='admin').id;
  const document=await upload(editor,owner,library,'保留核对资料');const route=`/api/documents/${document}`;
  const versions=async()=>get(owner,route+'/versions');
  for(const number of [2,3]){
    const r=await editor.context.post(route+'/versions',{headers:editor.headers,multipart:{currentVersion:String((await get(editor,route)).version),note:'核对保留范围',file:{name:`修订${number}.txt`,mimeType:'text/plain',buffer:Buffer.from('核对金额'+number+'00元')}}});assert.equal(r.status(),200);
    if(number===2){await change(editor,'post',route+'/versions/2/transition',{version:0,action:'submit'});await change(owner,'post',route+'/versions/2/transition',{version:1,action:'approve'});}
  }
  const reason='业务核查 <b>仍须保留</b>';
  await change(owner,'put',route+'/access',{restricted:true,userIds:[ownerId,editorId],version:(await get(owner,route)).version});
  await change(owner,'post',route+'/retention-hold',{version:0,active:true,reason});
  const before=await get(owner,route), quota=(await get(owner,'/api/libraries')).find(l=>l.id===library).usedBytes;
  await change(owner,'delete',route+'?version='+before.version);
  assert.equal((await editor.context.get(route)).status(),404);
  assert.equal((await get(editor,`/api/search/fulltext?libraryId=${library}&q=核对&mode=exact`)).total,0);
  const review=await get(owner,route+'/recycle-review');assert.equal(review.retainedVersions,3);assert.equal(review.unfinishedVersions,1);assert.equal(review.logicalBytes,quota);assert.equal(review.searchChunks,0);assert.equal(review.unfinishedTasks,0);assert.ok(review.restorable);assert.ok(review.hold.active);
  assert.equal((await editor.context.get(route+'/recycle-review')).status(),404);
  const page=await openUi(),errors=[];page.on('pageerror',e=>errors.push(e.message));
  await page.getByRole('navigation',{name:'主导航'}).getByRole('button',{name:'知识库',exact:true}).click();await page.getByRole('button',{name:/提醒策略验证库/}).click();
  async function openRecycle(){await page.getByRole('button',{name:'知识库设置',exact:true}).hover();await page.getByRole('menuitem',{name:'资料回收站',exact:true}).click();}
  const recycle=page.getByRole('dialog',{name:'资料回收站',exact:true}),panel=page.getByRole('dialog',{name:'保留与恢复核对',exact:true});
  await openRecycle();await recycle.getByRole('row').filter({hasText:'保留核对资料'}).getByRole('button',{name:'保留与恢复',exact:true}).click();
  await panel.getByText('保留冻结中',{exact:true}).waitFor();assert.ok((await panel.innerText()).includes('未完成修订 1'));
  assert.ok((await panel.innerText()).includes(reason));assert.equal(await panel.locator('b').count(),0);
  await page.screenshot({path:path.join(root,'docs/evidence/recycle-review-desktop.png'),fullPage:true,animations:'disabled'});
  passed('回收站按服务器显示恢复期限，核对3个保留版本及未完成修订、逻辑容量、索引退出和冻结原因，编辑无管理权限不能读取核对面板');
  await panel.getByRole('button',{name:'恢复这份资料',exact:true}).click();await panel.waitFor({state:'hidden'});
  const restored=await get(owner,route);assert.equal(restored.content,'核对金额200元');assert.ok(restored.restricted);
  assert.equal((await get(owner,route+'/retention-hold')).active,true);assert.equal((await versions()).length,3);
  assert.equal((await get(owner,`/api/search/fulltext?libraryId=${library}&q=200&mode=exact`)).total,1);
  assert.equal((await get(owner,'/api/libraries')).find(l=>l.id===library).usedBytes,quota);
  assert.equal((await owner.context.post(route+'/restore',{headers:owner.headers,data:{version:review.documentVersion}})).status(),409);
  passed('网页核对面板恢复保留原白名单、冻结、版本和容量，发布正文重新进入检索，陈旧恢复请求被409拒绝');
  const expired=await upload(editor,owner,library,'超期核对资料');const expiredRoute=`/api/documents/${expired}`;
  await change(owner,'delete',expiredRoute+'?version='+(await get(owner,expiredRoute)).version);
  execFileSync('py',['-3.13',path.join(root,'tools/age-recycle-fixture.py'),'--document',String(expired)],{cwd:root,stdio:'pipe'});
  await until(async()=> (await get(owner,`/api/libraries/${library}/recycle-bin`)).find(d=>d.id===expired)?.restorable===false,'expired server state');
  const expiredRow=recycle.getByRole('row').filter({hasText:'超期核对资料'});
  await expiredRow.getByText('已过恢复期',{exact:true}).waitFor();assert.equal(await expiredRow.getByRole('button',{name:'恢复资料',exact:true}).isDisabled(),true);
  await expiredRow.getByRole('button',{name:'保留与恢复',exact:true}).click();await panel.getByText('已过恢复期',{exact:true}).waitFor();
  assert.equal(await panel.getByRole('button',{name:'恢复这份资料',exact:true}).isDisabled(),true);
  const expiredReview=await get(owner,expiredRoute+'/recycle-review');assert.equal((await owner.context.post(expiredRoute+'/restore',{headers:owner.headers,data:{version:expiredReview.documentVersion}})).status(),409);
  await page.setViewportSize({width:390,height:844});await until(async()=>{const b=await panel.boundingBox();return b&&b.x>=-.5&&b.x+b.width<=390.5;},'mobile recovery panel');
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth+1),false);
  await page.screenshot({path:path.join(root,'docs/evidence/recycle-review-mobile.png'),fullPage:true,animations:'disabled'});
  passed('31天超期资料在列表和核对面板均禁用恢复，服务端拒绝绕过；390px无横向溢出');
  await panel.locator('.ant-drawer-close').click();await panel.waitFor({state:'hidden'});
  await page.setViewportSize({width:1440,height:1000});
  await change(owner,'delete',route+'?version='+(await get(owner,route)).version);
  await recycle.getByRole('row').filter({hasText:'保留核对资料'}).getByRole('button',{name:'保留与恢复',exact:true}).click();await panel.getByText('保留冻结中',{exact:true}).waitFor();
  const oldPlan=await get(owner,route+'/recycle-review');await change(owner,'post',route+'/restore',{version:oldPlan.documentVersion});
  await until(async()=>!(await panel.isVisible())||await panel.getByText('核对信息暂不可用，内容已隐藏',{exact:true}).isVisible(),'stale review hidden after external restore');
  if(await panel.isVisible())assert.equal(await panel.getByRole('button',{name:'恢复这份资料',exact:true}).count(),0);
  assert.deepEqual(errors,[]);passed('其他窗口恢复后原核对窗关闭或隐藏旧数据，当前流程无未处理浏览器异常');
  report('recycle-lifecycle',{formalAcceptance:false,modelCalls:false,permanentDeletionEnabled:false,browserErrors:errors.length});
}
run(main,'recycle-lifecycle');
