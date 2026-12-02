const {fs,path,root,config,assert,get,change,setup,upload,passed,report,run}=require('./governance-e2e-support.cjs');
const {execFileSync}=require('child_process');const crypto=require('crypto');
function stage(name){execFileSync('py',['-3.13',path.join(root,'tools/purge-ledger-fixture.py'),'--stage',name],{cwd:root,stdio:'pipe'});}
function age(id){execFileSync('py',['-3.13',path.join(root,'tools/age-recycle-fixture.py'),'--document',String(id)],{cwd:root,stdio:'pipe'});}
run(async()=>{
 const {owner,editor,library}=await setup('ledger');
 const document=await upload(editor,owner,library,'旧备份不得复活的资料');
 const externalBytes=Buffer.from('%PDF-erased-before-recovery');
 const externalReply=await editor.context.post(`/api/libraries/${library}/documents`,{headers:editor.headers,multipart:{file:{name:'待销毁原件.pdf',mimeType:'application/pdf',buffer:externalBytes}}});assert.equal(externalReply.status(),200);
 const external=(await externalReply.json()).id;
 const liveBytes=Buffer.concat([Buffer.from('%PDF-unrelated-live\n'),Buffer.alloc(310000,32)]);
 const liveReply=await editor.context.post(`/api/libraries/${library}/documents`,{headers:editor.headers,multipart:{file:{name:'保留原件.pdf',mimeType:'application/pdf',buffer:liveBytes}}});assert.equal(liveReply.status(),200);
 for(const id of [document,external]){await change(owner,'delete',`/api/documents/${id}?version=`+(await get(owner,`/api/documents/${id}`)).version);age(id);}
 fs.writeFileSync(path.join(root,'.local/purge-ledger-fixture.json'),JSON.stringify({run:'purge_ledger_'+crypto.randomUUID().replaceAll('-',''),document,external,library,live:(await liveReply.json()).id,liveSha:crypto.createHash('sha256').update(liveBytes).digest('hex')},null,2));
 stage('before');passed('启用独立台账后保存销毁前的真实MySQL及原件备份');
 const late=await upload(editor,owner,library,'备份后新增并销毁的资料');
 await change(owner,'delete',`/api/documents/${late}?version=`+(await get(owner,`/api/documents/${late}`)).version);age(late);
 const earlyPath=path.join(root,'.local/purge-ledger-fixture.json');const early=JSON.parse(fs.readFileSync(earlyPath,'utf8'));early.late=late;fs.writeFileSync(earlyPath,JSON.stringify(early,null,2));
 for(const id of [document,external,late]){
  const plan=await get(owner,`/api/documents/${id}/purge-preview`);
  await change(owner,'post',`/api/documents/${id}/purge`,{documentVersion:plan.documentVersion,holdVersion:plan.holdVersion,fingerprint:plan.fingerprint,requestId:crypto.randomUUID(),confirmation:plan.title,reason:'回收期届满，恢复后不得重新开放'});
 }
 await change(owner,'post',`/api/documents/${external}/purge/cleanup`);
 assert.equal((await get(owner,`/api/documents/${external}/purge`)).pendingObjects,0);
 stage('after');passed('通过当前授权入口销毁三份资料，包含备份后新增资料，独立保留最新认证台账');
 const fixturePath=path.join(root,'.local/purge-ledger-fixture.json');const fixture=JSON.parse(fs.readFileSync(fixturePath,'utf8'));fixture.quota=(await get(owner,'/api/libraries')).find(l=>l.id===library).usedBytes;fs.writeFileSync(fixturePath,JSON.stringify(fixture,null,2));
 report('purge-ledger',{formalAcceptance:false,modelCalls:false});
},'purge-ledger');
