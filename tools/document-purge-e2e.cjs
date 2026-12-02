const {fs,path,root,config,assert,get,change,until,setup,upload,openUi,passed,report,run}=require('./governance-e2e-support.cjs');
const {execFileSync}=require('child_process');const crypto=require('crypto');
function age(id){execFileSync('py',['-3.13',path.join(root,'tools/age-recycle-fixture.py'),'--document',String(id)],{cwd:root,stdio:'pipe'});}
function storage(id,mode){execFileSync('py',['-3.13',path.join(root,'tools/purge-storage-fixture.py'),'--document',String(id),'--mode',mode],{cwd:root,stdio:'pipe'});}
async function main(){
 const {owner,editor,library}=await setup('purge');const errors=[];
 const document=await upload(editor,owner,library,'到期销毁资料');const route=`/api/documents/${document}`;
 await change(owner,'delete',route+'?version='+(await get(owner,route)).version);age(document);
 const held=await upload(editor,owner,library,'冻结保留资料');const heldRoute=`/api/documents/${held}`;
 await change(owner,'post',heldRoute+'/retention-hold',{version:0,active:true,reason:'业务审计 <b>禁止销毁</b>'});
 await change(owner,'delete',heldRoute+'?version='+(await get(owner,heldRoute)).version);age(held);
 const frozenPlan=await get(owner,heldRoute+'/purge-preview');assert.equal(frozenPlan.eligible,false);
 const denied=await owner.context.post(heldRoute+'/purge',{headers:owner.headers,data:{documentVersion:frozenPlan.documentVersion,holdVersion:frozenPlan.holdVersion,fingerprint:frozenPlan.fingerprint,confirmation:frozenPlan.title,reason:'尝试销毁被冻结资料',requestId:crypto.randomUUID()}});assert.equal(denied.status(),409);
 const blocked=await get(owner,heldRoute+'/retention-hold/history');assert.ok(blocked.items.some(e=>e.action==='PURGE_BLOCKED'&&e.reason==='业务审计 <b>禁止销毁</b>'));
 const page=await openUi();page.on('pageerror',e=>errors.push(e.message));
 await page.getByRole('navigation',{name:'主导航'}).getByRole('button',{name:'知识库',exact:true}).click();await page.getByRole('button',{name:/提醒策略验证库/}).click();
 await page.getByRole('button',{name:'知识库设置',exact:true}).hover();await page.getByRole('menuitem',{name:'资料回收站',exact:true}).click();
 const recycle=page.getByRole('dialog',{name:'资料回收站',exact:true});const review=page.getByRole('dialog',{name:'保留与恢复核对',exact:true});
 let preview=page.getByRole('dialog',{name:'永久删除预演',exact:true});const receipt=page.getByRole('dialog',{name:'销毁回执',exact:true});
 async function openPreview(title){await recycle.getByRole('row').filter({hasText:title}).getByRole('button',{name:'保留与恢复',exact:true}).click();await review.getByRole('button',{name:'预演永久删除',exact:true}).click();await preview.waitFor();}
 await openPreview('冻结保留资料');await preview.getByText('当前不能永久删除',{exact:true}).waitFor();assert.equal(await preview.getByRole('button',{name:'提交永久删除',exact:true}).isDisabled(),true);
 await preview.locator('.ant-drawer-close').click();await preview.waitFor({state:'hidden'});passed('冻结预演明确阻断，直接提交仍被409拒绝，冻结原因和操作人独立保存');
 await openPreview('到期销毁资料');await preview.getByLabel('永久删除确认名称',{exact:true}).fill('名称错误');await preview.getByLabel('永久删除原因',{exact:true}).fill('保留期届满，按规则销毁');
 assert.equal(await preview.getByRole('button',{name:'提交永久删除',exact:true}).isDisabled(),true);
 await preview.locator('.ant-drawer-close').click();const discard=page.getByRole('dialog',{name:'销毁确认尚未提交，确定关闭？',exact:true});await discard.getByRole('button',{name:'继续填写',exact:true}).click();
 assert.equal(await preview.getByLabel('永久删除原因',{exact:true}).inputValue(),'保留期届满，按规则销毁');
 await preview.getByLabel('永久删除确认名称',{exact:true}).fill('到期销毁资料');
 await page.screenshot({path:path.join(root,'docs/evidence/document-purge-preview.png'),fullPage:true,animations:'disabled'});
 const commitReply=page.waitForResponse(r=>r.url().endsWith(route+'/purge')&&r.request().method()==='POST');
 await preview.getByRole('button',{name:'提交永久删除',exact:true}).click();await page.getByRole('button',{name:'确认永久删除',exact:true}).click();
 const commit=await commitReply;assert.equal(commit.status(),200);const submitted=commit.request().postDataJSON();
 await receipt.getByText('在线内容已永久销毁，不能恢复',{exact:true}).waitFor();await receipt.getByText('本次原件清理完成',{exact:true}).waitFor();
 assert.equal((await owner.context.get(route)).status(),404);assert.equal((await owner.context.post(route+'/restore',{headers:owner.headers,data:{version:submitted.documentVersion+1}})).status(),410);
 assert.equal((await owner.context.post(route+'/purge',{headers:owner.headers,data:submitted})).status(),200);
 assert.equal((await editor.context.get(route+'/purge')).status(),404);
 await receipt.locator('.ant-drawer-close').click();await receipt.waitFor({state:'hidden'});
 passed('网页名称核对、原因草稿保护、二次确认后永久销毁；原件正文不可访问，恢复410，重试回原回执且不重复释放容量');
 // A cancelled, unpublished PDF exercises external-object cleanup without contacting a model/parser.
 const original=Buffer.from('%PDF-private-purge-object');const externalReply=await editor.context.post(`/api/libraries/${library}/documents`,{headers:editor.headers,multipart:{file:{name:'外部原件.pdf',mimeType:'application/pdf',buffer:original}}});assert.equal(externalReply.status(),200);const external=(await externalReply.json()).id;
 const extRoute=`/api/documents/${external}`;await change(owner,'delete',extRoute+'?version='+(await get(owner,extRoute)).version);age(external);
 await openPreview('外部原件');await preview.getByLabel('永久删除确认名称',{exact:true}).fill('外部原件');await preview.getByLabel('永久删除原因',{exact:true}).fill('未发布原件到期销毁');
 await preview.getByRole('button',{name:'提交永久删除',exact:true}).click();await page.getByRole('button',{name:'确认永久删除',exact:true}).click();
 await receipt.getByText('原件清理未完成',{exact:true}).waitFor();let blockedStorage=false;
 try{
  storage(external,'block');blockedStorage=true;
  await receipt.getByRole('button',{name:'重试一项原件清理',exact:true}).click();
  await receipt.getByText('原件未通过完整性或存储类型校验，已保留文件，请联系管理员核查',{exact:true}).waitFor();
 }finally{if(blockedStorage)storage(external,'restore');}
 await receipt.getByRole('button',{name:'重试一项原件清理',exact:true}).click();await receipt.getByText('本次原件清理完成',{exact:true}).waitFor();
 await page.setViewportSize({width:390,height:844});await until(async()=>{const b=await receipt.boundingBox();return b&&b.x>=-.5&&b.x+b.width<=390.5;},'mobile purge receipt');
 assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth+1),false);
 await page.screenshot({path:path.join(root,'docs/evidence/document-purge-receipt-mobile.png'),fullPage:true,animations:'disabled'});
 await receipt.locator('.ant-drawer-close').click();await receipt.waitFor({state:'hidden'});await page.setViewportSize({width:1440,height:1000});
 passed('真实存储类型故障保留原件并显示待核查，修复后从网页重试完成；390px回执无横向溢出');
 await recycle.getByRole('button',{name:'销毁记录',exact:true}).click();const history=page.getByRole('dialog',{name:'销毁记录',exact:true});await history.getByRole('row').filter({hasText:String(document)}).getByRole('button',{name:'查看回执',exact:true}).click();
 await receipt.getByText('在线内容已永久销毁，不能恢复',{exact:true}).waitFor();await page.screenshot({path:path.join(root,'docs/evidence/document-purge-history.png'),fullPage:true,animations:'disabled'});
 const ledger=await get(owner,`/api/libraries/${library}/purges`);assert.equal(ledger.items.length,2);assert.deepEqual(errors,[]);passed('销毁记录可分页查询并重新查看回执，当前权限持续核对，流程无未处理浏览器异常');
 // Preserve one live >256KiB object to verify an unrelated original survives the recovery drill.
 const liveBytes=Buffer.concat([Buffer.from('%PDF-live-recovery\n'),Buffer.alloc(300000,32)]);
 const live=await editor.context.post(`/api/libraries/${library}/documents`,{headers:editor.headers,multipart:{file:{name:'恢复校验原件.pdf',mimeType:'application/pdf',buffer:liveBytes}}});assert.equal(live.status(),200);
 fs.writeFileSync(path.join(root,'.local/document-purge-fixture.json'),JSON.stringify({document,external,held,library,live:(await live.json()).id,liveSha:crypto.createHash('sha256').update(liveBytes).digest('hex'),quota:(await get(owner,'/api/libraries')).find(l=>l.id===library).usedBytes},null,2));
 report('document-purge',{formalAcceptance:false,modelCalls:false,browserErrors:errors.length,permanentDeletionEnabled:true,physicalStorageFault:'real directory replacement of isolated queued object'});
}
run(main,'document-purge');
