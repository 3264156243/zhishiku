const {fs,path,root,config,assert,login,get,run}=require('./governance-e2e-support.cjs');const crypto=require('crypto');
run(async()=>{
 const f=JSON.parse(fs.readFileSync(path.join(root,'.local/purge-ledger-fixture.json'),'utf8'));
 const owner=await login('admin',config['knowledge.bootstrap.password']);
 for(const id of [f.document,f.external]){
  assert.equal((await owner.context.get(`/api/documents/${id}`)).status(),404);
  assert.equal((await owner.context.post(`/api/documents/${id}/restore`,{headers:owner.headers,data:{version:0}})).status(),410);
  assert.equal((await get(owner,`/api/documents/${id}/purge`)).documentId,id);
 }
 let receipt=await get(owner,`/api/documents/${f.external}/purge`);assert.equal(receipt.pendingObjects,1);
 await owner.context.post(`/api/documents/${f.external}/purge/cleanup`,{headers:owner.headers});
 assert.equal((await get(owner,`/api/documents/${f.external}/purge`)).pendingObjects,0);
 const original=await owner.context.post(`/api/documents/${f.live}/download`,{headers:owner.headers});assert.equal(original.status(),200);
 const bytes=await original.body();assert.ok(bytes.length>262144);assert.equal(crypto.createHash('sha256').update(bytes).digest('hex'),f.liveSha);
 assert.equal((await get(owner,'/api/libraries')).find(l=>l.id===f.library).usedBytes,f.quota);
 assert.equal((await owner.context.get(`/api/documents/${f.late}`)).status(),404);
 const created=await owner.context.post(`/api/libraries/${f.library}/documents`,{headers:owner.headers,multipart:{file:{name:'恢复后新资料.txt',mimeType:'text/plain',buffer:Buffer.from('recovered upload')}}});assert.equal(created.status(),200);assert.ok((await created.json()).id>f.late);
 console.log('Pre-destruction backup restored: two tombstones enforced; restored original safely reclaimed; unrelated original SHA/quota preserved.');
},'purge-ledger-restore');
