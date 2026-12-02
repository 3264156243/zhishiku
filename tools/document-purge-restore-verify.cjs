const {fs,path,root,config,assert,login,get,run}=require('./governance-e2e-support.cjs');const crypto=require('crypto');
run(async()=>{
 const f=JSON.parse(fs.readFileSync(path.join(root,'.local/document-purge-fixture.json'),'utf8'));const owner=await login('admin',config['knowledge.bootstrap.password']);
 for(const id of [f.document,f.external]){
  const receipt=await get(owner,`/api/documents/${id}/purge`);assert.equal(receipt.documentId,id);
  assert.equal((await owner.context.get(`/api/documents/${id}`)).status(),404);
  assert.equal((await owner.context.post(`/api/documents/${id}/restore`,{headers:owner.headers,data:{version:0}})).status(),410);
 }
 const pending=await get(owner,`/api/documents/${f.external}/purge`);assert.equal(pending.pendingObjects,1);
 const retry=await owner.context.post(`/api/documents/${f.external}/purge/cleanup`,{headers:owner.headers});assert.equal(retry.status(),200);assert.equal((await retry.json()).pendingObjects,0);
 const original=await owner.context.post(`/api/documents/${f.live}/download`,{headers:owner.headers});assert.equal(original.status(),200);const bytes=await original.body();assert.ok(bytes.length>262144);assert.equal(crypto.createHash('sha256').update(bytes).digest('hex'),f.liveSha);
 assert.equal((await get(owner,'/api/libraries')).find(l=>l.id===f.library).usedBytes,f.quota);
 const hold=await get(owner,`/api/documents/${f.held}/retention-hold`);assert.ok(hold.active);const events=await get(owner,`/api/documents/${f.held}/retention-hold/history`);assert.ok(events.items.some(e=>e.action==='PURGE_BLOCKED'));
 console.log('Restored application: permanent tombstones, pending cleanup retry, audit, quota and unrelated original verified.');
},'document-purge-restore');
