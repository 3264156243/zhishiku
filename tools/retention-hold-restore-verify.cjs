const {fs,path,root,assert,login,get,run}=require('./governance-e2e-support.cjs');
run(async()=>{
  const fixture=JSON.parse(fs.readFileSync(path.join(root,'.local/retention-hold-fixture.json'),'utf8'));
  const owner=await login('admin',require('./governance-e2e-support.cjs').config['knowledge.bootstrap.password']);
  const route=`/api/documents/${fixture.document}`;
  const hold=await get(owner,route+'/retention-hold');assert.equal(hold.active,true);assert.equal(hold.version,fixture.holdVersion);
  assert.equal(hold.reason,'归档前保留，恢复验证');
  const history=await get(owner,route+'/retention-hold/history');assert.ok(history.items.some(e=>e.action==='CLEANUP_BLOCKED'));
  const plan=await get(owner,route+'/versions/retention?keepCount=1');assert.equal(plan.candidates.length,1);assert.equal(plan.hold.active,true);
  const libraries=await get(owner,'/api/libraries');const used=libraries.find(l=>l.id===fixture.library).usedBytes;
  const response=await owner.context.post(route+'/versions/retention/cleanup',{headers:owner.headers,data:{documentVersion:plan.documentVersion,keepCount:plan.keepCount,candidates:plan.candidates}});assert.equal(response.status(),409);
  assert.equal((await get(owner,'/api/libraries')).find(l=>l.id===fixture.library).usedBytes,used);
  assert.ok((await get(owner,route)).content.includes('300'));
  const original=await owner.context.post(route+'/download',{headers:owner.headers});assert.equal(original.status(),200);assert.deepEqual(await original.body(),Buffer.from('金额300'));
  console.log('Restored application: hold, reasons, blocked audit, current content and cleanup guard verified.');
},'retention-hold-restore');
