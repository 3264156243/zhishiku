const {fs,path,root,config,assert,get,change,until,setup,upload,openUi,passed,report,run}=require('./governance-e2e-support.cjs');
const {execFileSync,spawn}=require('child_process');const crypto=require('crypto');
run(async()=>{
 const {owner,editor,library}=await setup('ledgerworker');const errors=[];
 execFileSync('py',['-3.13',path.join(root,'tools/purge-ledger-worker-fixture.py')],{cwd:root,stdio:'pipe'});
 const fixturePath=path.join(root,'.local/ledger-worker-fixture.json');const f=JSON.parse(fs.readFileSync(fixturePath,'utf8'));
 const document=await upload(editor,owner,library,'自动同步销毁资料');const route=`/api/documents/${document}`;
 await change(owner,'delete',route+'?version='+(await get(owner,route)).version);
 execFileSync('py',['-3.13',path.join(root,'tools/age-recycle-fixture.py'),'--document',String(document)],{cwd:root,stdio:'pipe'});
 const plan=await get(owner,route+'/purge-preview');
 await change(owner,'post',route+'/purge',{documentVersion:plan.documentVersion,holdVersion:plan.holdVersion,fingerprint:plan.fingerprint,requestId:crypto.randomUUID(),confirmation:plan.title,reason:'到期销毁并同步独立台账'});
 assert.equal((await get(owner,route+'/purge/ledger')).state,'PENDING');
 assert.equal((await get(owner,route+'/purge/ledger')).workerOnline,false);
 assert.equal((await editor.context.get(route+'/purge/ledger')).status(),404);
 assert.equal((await owner.context.post(route+'/purge/ledger/retry')).status(),403);
 passed('销毁提交后持久待办待同步，未连接状态明确；编辑者不可查看，无CSRF不可申请重试');
 const key=path.join(f.vault,'key.bin'),parked=path.join(f.vault,'key.parked');
 assert.ok(path.resolve(f.vault).startsWith(path.join(root,'.local','independent-ledgers')+path.sep));
 fs.renameSync(key,parked);
 const output=fs.openSync(path.join(root,'.local/worker-e2e-process.log'),'w');let worker;
 try{
  worker=spawn(path.join(root,'processor/.venv/Scripts/python.exe'),[path.join(root,'tools/purge-ledger-worker.py'),'--config',path.join(root,'.local/e2e.properties'),'--vault',f.vault],{cwd:root,windowsHide:true,stdio:['ignore',output,output]});
  await until(async()=>!!(await get(owner,route+'/purge/ledger')).lastCode,'persistent worker failure');
  const failed=await get(owner,route+'/purge/ledger');assert.equal(failed.state,'PENDING');assert.ok(failed.attempts>=1);assert.equal(failed.workerOnline,false);
  const page=await openUi();page.on('pageerror',e=>errors.push(e.message));
  await page.getByRole('navigation',{name:'主导航'}).getByRole('button',{name:'知识库',exact:true}).click();await page.getByRole('button',{name:/提醒策略验证库/}).click();
  await page.getByRole('button',{name:'知识库设置',exact:true}).hover();await page.getByRole('menuitem',{name:'资料回收站',exact:true}).click();
  const recycle=page.getByRole('dialog',{name:'资料回收站',exact:true});await recycle.getByRole('button',{name:'销毁记录',exact:true}).click();
  await page.getByRole('dialog',{name:'销毁记录',exact:true}).getByRole('row').filter({hasText:String(document)}).getByRole('button',{name:'查看回执',exact:true}).click();
  const receipt=page.getByRole('dialog',{name:'销毁回执',exact:true});await receipt.getByText('销毁台账尚未同步',{exact:true}).waitFor();
  await page.screenshot({path:path.join(root,'docs/evidence/ledger-worker-pending.png'),fullPage:true,animations:'disabled'});
  passed('真实密钥不可用使后台同步失败，待办和退避持久保留，网页显示失败而非同步完成');
  fs.renameSync(parked,key);
  await receipt.getByRole('button',{name:'申请台账同步重试',exact:true}).click();
  const limited=await owner.context.post(route+'/purge/ledger/retry',{headers:owner.headers});assert.ok([200,409].includes(limited.status()));
  await receipt.getByText('销毁台账已同步',{exact:true}).waitFor({timeout:25000});
  assert.equal((await get(owner,route+'/purge/ledger')).lastCode,null);
  await page.setViewportSize({width:390,height:844});assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth+1),false);
  await page.screenshot({path:path.join(root,'docs/evidence/ledger-worker-synced-mobile.png'),fullPage:true,animations:'disabled'});
  assert.deepEqual(errors,[]);passed('修复输出条件后网页申请重试，独立台账自动完成同步；390px布局无溢出和浏览器异常');
  f.document=document;f.library=library;fs.writeFileSync(fixturePath,JSON.stringify(f,null,2));
  report('ledger-worker',{formalAcceptance:false,modelCalls:false,browserErrors:errors.length});
 }finally{
  if(fs.existsSync(parked))fs.renameSync(parked,key);
  if(worker&&worker.exitCode===null){worker.kill();await new Promise(resolve=>worker.once('exit',resolve));}
  fs.closeSync(output);
 }
},'ledger-worker');
