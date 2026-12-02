const {fs,path,root,assert,password,get,change,until,setup,openUi,passed,report,run}=require('./governance-e2e-support.cjs');
const files=[
  ['历史文本.txt',null,'文本查看器'],['历史说明.md',null,'Markdown查看器'],
  ['历史制度.pdf','文字.pdf','PDF阅读器'],['历史办法.docx','制度.docx','Word查看器'],
  ['历史标准.xlsx','标准.xlsx','Excel查看器'],['历史培训.pptx','培训.pptx','PPT查看器'],
  ['历史PNG扫描.png','扫描.png','图片查看器'],['历史JPG扫描.jpg','扫描.jpg','图片查看器'],['历史JPEG扫描.jpeg','扫描.jpg','图片查看器'],
];
async function main(){
  const {owner,editor,editorName,editorId,library}=await setup('revision_reader');
  const documents=[];
  for(const [name,fixture,label] of files){
    const original=fixture?fs.readFileSync(path.join(root,'.local/parser-fixtures',fixture)):Buffer.from(name.endsWith('.md')?'# 历史版说明\n\n**保留原始排版**\n\n- 金额100元\n\n<script>window.__historyInjected=true</script>':'历史文本金额100元');
    const res=await editor.context.post(`/api/libraries/${library}/documents`,{headers:editor.headers,multipart:{file:{name,mimeType:'application/octet-stream',buffer:original}}});assert.equal(res.status(),200);
    const id=(await res.json()).id,route=`/api/documents/${id}`;
    await until(async()=>{const d=await get(editor,route);assert.notEqual(d.parseState,'FAILED',name);return d.parseState==='READY';},name+' parsed');
    await change(editor,'post',route+'/transition',{version:(await get(editor,route)).version,action:'submit'});
    await change(owner,'post',route+'/transition',{version:(await get(owner,route)).version,action:'approve'});
    const revised=await editor.context.post(route+'/versions',{headers:editor.headers,multipart:{currentVersion:String((await get(editor,route)).version),note:'当前内容改为文本，核对历史原件不串版',file:{name:'当前内容.txt',mimeType:'text/plain',buffer:Buffer.from(name+' 当前内容金额200元')}}});assert.equal(revised.status(),200);
    await change(editor,'post',route+'/versions/2/transition',{version:0,action:'submit'});await change(owner,'post',route+'/versions/2/transition',{version:1,action:'approve'});
    assert.equal((await get(editor,route)).filename,'当前内容.txt');
    assert.deepEqual(await (await editor.context.post(route+'/versions/1/download',{headers:editor.headers})).body(),original);
    documents.push({id,route,name,label,original});
  }
  await change(owner,'put',`/api/libraries/${library}/members`,{userId:editorId,role:'READER',canDownload:false});
  const page=await openUi(editorName,password),errors=[];page.on('pageerror',e=>errors.push(e.message));
  await page.getByRole('navigation',{name:'主导航'}).getByRole('button',{name:'知识库',exact:true}).click();await page.getByRole('button',{name:/提醒策略验证库/}).click();
  const reader=page.getByRole('main',{name:'资料阅读器',exact:true});
  for(const d of documents){
    await page.getByRole('button',{name:d.name.replace(/\.[^.]+$/,''),exact:true}).click();
    await reader.getByRole('button',{name:'更多操作',exact:true}).click();
    const manage=page.getByRole('dialog',{name:'资料管理',exact:true});await manage.getByRole('button',{name:'内容版本',exact:true}).click();
    const versions=page.getByRole('dialog',{name:'内容版本',exact:true});
    const response=d.original&&/\.(pdf|docx|xlsx|pptx|png|jpe?g)$/.test(d.name)
      ?page.waitForResponse(r=>r.url().includes(`${d.route}/versions/1/preview?page=1`)&&r.request().method()==='POST'):null;
    await versions.getByRole('button',{name:'V1',exact:true}).click();
    const historical=page.getByRole('dialog',{name:'版本原件 · V1',exact:true});
    await historical.getByText(d.label,{exact:true}).waitFor();assert.equal(await historical.getByRole('button',{name:'下载此原件',exact:true}).count(),0);
    if(response){const r=await response;assert.equal(r.status(),200);assert.equal(r.headers()['cache-control'],'no-store');}
    if(d.label==='Markdown查看器'){
      await historical.getByRole('heading',{name:'历史版说明',exact:true}).waitFor();
      assert.equal(await historical.locator('.note-markdown-preview strong').innerText(),'保留原始排版');
      assert.equal(await page.evaluate(()=>window.__historyInjected),undefined);
      await page.screenshot({path:path.join(root,'docs/evidence/revision-reader-markdown.png'),fullPage:true,animations:'disabled'});
    }else if(d.label==='文本查看器')assert.ok((await historical.locator('.source-text').innerText()).includes('100元'));
    else if(['PDF阅读器','图片查看器'].includes(d.label))await until(async()=>historical.locator('.source-image').evaluateAll(xs=>xs.length===1&&xs[0].complete&&xs[0].naturalWidth>0),'historical image loaded');
    else {
      const converted=historical.frameLocator('iframe').locator('.preview-document');await converted.waitFor();
      const expected={'Word查看器':'差旅住宿上限500元','Excel查看器':'住宿500元','PPT查看器':'研发知识分享流程'}[d.label];
      assert.ok((await converted.innerText()).includes(expected),d.name+' historical Office content');
    }
    assert.equal((await editor.context.post(d.route+'/versions/1/download',{headers:editor.headers})).status(),403);
    if(d.label==='PDF阅读器')await page.screenshot({path:path.join(root,'docs/evidence/revision-reader-pdf.png'),fullPage:true,animations:'disabled'});
    passed(d.name+'：当前版为TXT时仍打开V1对应阅读器，历史原件字节一致，仅阅读权限无需下载授权');
    if(d===documents.at(-1)){
      await page.setViewportSize({width:390,height:844});
      await until(async()=>{const b=await historical.boundingBox();return b&&b.width<=390&&b.x>=0;},'mobile historical reader layout');
      assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth+1),false);
      await page.screenshot({path:path.join(root,'docs/evidence/revision-reader-mobile.png'),fullPage:true,animations:'disabled'});
      const plan=await get(owner,d.route+'/versions/retention?keepCount=1');assert.equal(plan.candidates.length,1);
      await change(owner,'post',d.route+'/versions/retention/cleanup',{documentVersion:plan.documentVersion,keepCount:plan.keepCount,candidates:plan.candidates});
      await historical.getByText('此版本暂不可用，内容已隐藏',{exact:true}).waitFor();
      assert.equal(await historical.locator('.source-viewer').count(),0);
      assert.ok((await historical.innerText()).includes('清理'));passed('390px历史阅读器无页面横向溢出，打开中的历史版被清理后隐藏画布并明确提示');
    }
    await historical.locator('.ant-modal-close').click();await historical.waitFor({state:'hidden'});
    await versions.locator('.ant-modal-close').click();await versions.waitFor({state:'hidden'});
    await manage.getByRole('button',{name:'关闭浮动面板',exact:true}).click();await reader.getByRole('button',{name:'返回资料列表',exact:true}).click();
  }
  assert.deepEqual(errors,[]);passed('所有阅读器流程无未处理浏览器异常');
  report('revision-reader',{supportedExtensions:files.map(x=>x[0].split('.').at(-1)),parser:'real local processor',noDownloadGrant:true});
}
run(main,'revision-reader');
