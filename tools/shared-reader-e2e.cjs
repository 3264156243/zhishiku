// Real HTTP/browser integration; run only with an isolated API and synthetic originals.
const fs=require('node:fs'),path=require('node:path'),assert=require('node:assert/strict');
const {randomUUID}=require('node:crypto'),{pathToFileURL}=require('node:url');
const root=path.resolve(__dirname,'..'),run=path.resolve(process.argv[2]);
assert(run.startsWith(path.join(root,'.local')+path.sep),'Use an isolated private fixture directory');
const modules=process.env.PLAYWRIGHT_MODULE||path.join(fs.readFileSync(path.join(root,'.local/p5-current-acceptance-path.txt'),'utf8').trim(),'node_modules/playwright');
const {chromium,request}=require(modules),base='http://127.0.0.1:18102',checks=[],errors=[],contexts=[],previews=[];
const secrets=[fs.readFileSync(path.join(run,'bootstrap.txt'),'utf8').trim()];let browser,server,page,failure;
const button=(page,name)=>page.getByRole('button',{name,exact:typeof name==='string'});
const clean=e=>secrets.reduce((text,s)=>text.replaceAll(s,'[redacted]'),String(e.stack||e)).slice(0,2000);
const note=(name,detail={})=>{checks.push({name,status:'passed',...detail});console.log('PASS '+name);};
async function call(a,method,route,data,expected=200){const r=await a.http[method]('/api'+route,{headers:a.headers,...(data===undefined?{}:{data})});assert.equal(r.status(),expected,method+' '+route);const text=await r.text();return text&&r.ok()?JSON.parse(text):null;}
async function login(username,password){
 const http=await request.newContext({baseURL:base});contexts.push(http);
 const csrf=async()=>{const r=await http.get('/api/auth/csrf');assert.equal(r.status(),200);const t=await r.json();return{[t.headerName]:t.token};};
 const r=await http.post('/api/auth/login',{form:{username,password},headers:await csrf()});assert.equal(r.status(),200);
 const a={http,username,password,headers:await csrf()};a.user=await call(a,'get','/auth/me');return a;
}
async function account(owner,username){
 const initial='Init!'+randomUUID(),password='Use!'+randomUUID();secrets.push(initial,password);
 await call(owner,'post','/admin/users',{username,password:initial,displayName:username});let a=await login(username,initial);
 await call(a,'post','/auth/password',{currentPassword:initial,newPassword:password});return login(username,password);
}
async function browserLogin(p,a){await p.goto('http://127.0.0.1:4197/workspace');await p.getByLabel('账号',{exact:true}).fill(a.username);await p.getByLabel('密码',{exact:true}).fill(a.password);await button(p,'登录').click();await p.getByRole('navigation',{name:'工作台页面'}).waitFor();}
async function main(){
 const owner=await login('round136_admin',secrets[0]),author=await account(owner,'shared_author'),viewer=await account(owner,'shared_reader');
 const {id:library}=await call(owner,'post','/libraries',{name:'共享阅读器合成验收库',description:'仅合成资料'});
 await call(owner,'put','/libraries/'+library+'/members',{userId:author.user.id,role:'EDITOR'});
 await call(owner,'put','/libraries/'+library+'/members',{userId:viewer.user.id,role:'READER',canDownload:false});
 const docs={};
 for(const ext of ['txt','md','docx','xlsx','pptx','pdf','png','jpg']){
  const r=await author.http.post('/api/libraries/'+library+'/documents',{headers:author.headers,multipart:{file:{name:'reader-'+ext+'.'+ext,mimeType:'application/octet-stream',buffer:fs.readFileSync(path.join(run,'fixtures','reader.'+ext))}}});assert.equal(r.status(),200,ext+' upload');const {id}=await r.json();
  let document;
  for(let i=0;i<120;i++){document=await call(author,'get','/documents/'+id);if(document.parseState==='READY')break;assert.notEqual(document.parseState,'FAILED',ext+' parsing');await new Promise(r=>setTimeout(r,500));}
  assert.equal(document.parseState,'READY',ext+' ready');await call(author,'post','/documents/'+id+'/transition',{version:document.version,action:'submit'});
  document=await call(owner,'get','/documents/'+id);await call(owner,'post','/documents/'+id+'/transition',{version:document.version,action:'approve'});docs[ext]=await call(viewer,'get','/documents/'+id);
 }
 note('八种合成文件经过真实上传、解析、独立审核，普通读者仅有阅读权限');
 const {preview}=await import(pathToFileURL(path.join(root,'frontend/node_modules/vite/dist/node/index.js')));process.chdir(path.join(root,'frontend'));process.env.KNOWLEDGE_API_TARGET=base;
 server=await preview({root:path.join(root,'frontend'),preview:{host:'127.0.0.1',port:4197,strictPort:true}});
 browser=await chromium.launch({channel:'msedge'});page=await browser.newPage({viewport:{width:1440,height:960}});page.setDefaultTimeout(20000);page.on('pageerror',e=>errors.push(clean(e)));
 const downloads=[];page.on('request',r=>{if(/\/documents\/\d+\/preview\?/.test(r.url()))previews.push(r.url());if(/\/documents\/\d+\/(download|original)(\?|$)/.test(r.url()))downloads.push(r.url());});
 await browserLogin(page,viewer);
 for(const [ext,doc]of Object.entries(docs)){
  await page.goto('http://127.0.0.1:4197/workspace/documents/'+doc.id);
  const reader=page.locator('.shared-document-reader .source-viewer');await reader.waitFor();await button(reader,'放大原件').waitFor();
  assert.equal(await reader.getAttribute('data-reader-type'),ext);
  if(['pdf','png','jpg'].includes(ext)){await reader.locator('img.source-image').waitFor();await button(reader,'旋转原件').click();assert((await reader.locator('img.source-image').getAttribute('style')).includes('90deg'));await button(reader,'拖动画布').click();assert.equal(await button(reader,'拖动画布').getAttribute('aria-pressed'),'true');}
  if(['docx','xlsx','pptx'].includes(ext))await reader.locator('iframe').waitFor();
  if(ext==='md'){await reader.getByText('Markdown 源码',{exact:true}).click();await reader.locator('.source-syntax').waitFor();assert((await reader.locator('.source-syntax').innerText()).includes('# 共享阅读器'));await reader.getByText('源文件',{exact:true}).click();await reader.locator('.note-markdown-preview').waitFor();}
  if(ext==='txt'){await reader.locator('.source-text-size').waitFor();await reader.locator('.source-text-leading').waitFor();}
  if(['pdf','xlsx','pptx'].includes(ext)){
   const label=ext==='pdf'?'下一页':ext==='xlsx'?'下一个工作表':'下一张幻灯片';await button(reader,label).click();
   await reader.locator('.source-page-number input').waitFor();await page.waitForFunction(()=>document.querySelector('.source-page-number input')?.value==='2');
   await page.waitForFunction(()=>!document.querySelector('.source-loading'));
  }
  await button(reader,'放大原件').click();note(ext+'共用阅读核心及对应控件可用');
 }
 assert.equal(downloads.length,0);note('全部格式预览未调用原件下载接口，不要求下载权限');
 const image=docs.png;await page.goto('http://127.0.0.1:4197/workspace/documents/'+image.id);await page.locator('img.source-image').waitFor();const before=previews.length;
 await page.waitForResponse(r=>new URL(r.url()).pathname==='/api/documents/'+image.id&&r.request().method()==='GET',{timeout:10000});assert.equal(previews.length,before);
 note('后台权限轮询不会重复请求或重置预览');
 await page.route('**/api/documents/'+image.id,route=>route.fulfill({status:503,contentType:'application/json',body:JSON.stringify({message:'隔离故障注入'})}));
 await page.waitForFunction(()=>!document.querySelector('.source-viewer'),null,{timeout:10000});await page.unroute('**/api/documents/'+image.id);await button(page,'重试').click();await page.locator('img.source-image').waitFor();note('读取失败隐藏旧画布，恢复后可重新核验阅读');
 await page.goto('http://127.0.0.1:4197/workspace/search');await page.getByLabel('搜索关键字',{exact:true}).fill(docs.md.title);await page.getByLabel('搜索关键字',{exact:true}).press('Enter');await page.locator('button.search-result').filter({hasText:docs.md.title}).first().click();
 await page.locator('dialog.reader .source-viewer').waitFor();assert.equal(await page.locator('dialog.reader .source-viewer').getAttribute('data-reader-type'),'md');
 assert((await page.locator('dialog.reader').boundingBox()).width>1000);await page.locator('dialog.reader .source-zoom-select').click();await page.locator('.ant-select-item-option-content').getByText('150%',{exact:true}).click();await page.locator('.ant-select-dropdown:visible').waitFor({state:'hidden'});
 await page.screenshot({path:path.join(run,'reader-desktop.png'),animations:'disabled'});await page.setViewportSize({width:390,height:844});assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));await page.screenshot({path:path.join(run,'reader-mobile.png'),animations:'disabled'});
 await button(page,'返回来源').click();await button(page,/切换到深色主题/).click();await page.goto('http://127.0.0.1:4197/workspace/documents/'+docs.txt.id);await page.locator('.source-text').waitFor();assert.equal(await page.locator('.zhixu-workspace').getAttribute('data-theme'),'dark');await page.screenshot({path:path.join(run,'reader-dark.png'),animations:'disabled'});
 note('搜索浮层阅读、缩放菜单、390px手机和深色主题可用');
 const c=await call(viewer,'post','/conversations/scoped',{title:'引用阅读合成验证',libraryIds:[library]});
 const detail=await call(viewer,'post','/conversations/'+c.id+'/turns',{version:c.version??0,requestId:randomUUID(),question:'差旅报销'});
 const cited=detail.turns.at(-1);assert(cited.evidence.some(item=>item.documentId!=null&&!item.unavailable));
 await page.goto('http://127.0.0.1:4197/workspace/chat/'+c.id);await page.locator('button.citation').first().click();await page.locator('dialog.reader .source-viewer').waitFor();
 if(cited.evidence.find(item=>item.documentId!=null&&!item.unavailable).location)await page.getByText(/引用位置：/).waitFor();
 await button(page,'返回来源').click();note('问答通过真实引用接口打开同一阅读核心并保留定位，生成仅用mock验证协议');
 await page.setViewportSize({width:1440,height:960});await page.goto('http://127.0.0.1:4197/workspace/documents/'+docs.txt.id);await page.locator('.source-text').waitFor();
 await call(owner,'delete','/libraries/'+library+'/members/'+viewer.user.id);await page.waitForFunction(()=>!document.querySelector('.source-viewer'),null,{timeout:10000});note('真实撤权后员工端旧正文和阅读控件隐藏');
 const admin=await browser.newPage({viewport:{width:1440,height:960}});admin.on('pageerror',e=>errors.push(clean(e)));await browserLogin(admin,owner);await admin.goto('http://127.0.0.1:4197/admin');
 await admin.getByRole('navigation',{name:'主导航'}).getByRole('button',{name:'知识问答',exact:true}).click();await admin.waitForURL('**/workspace/chat');await admin.getByRole('navigation',{name:'工作台页面'}).waitFor();
 note('后台知识问答进入同一员工助手工作区，共用登录与会话');
 const managed=await call(owner,'post','/conversations/scoped',{title:'管理员会话管理合成',libraryIds:[library]});
 await call(owner,'post','/conversations/'+managed.id+'/turns',{version:managed.version??0,requestId:randomUUID(),question:'差旅报销'});
 await admin.goto('http://127.0.0.1:4197/admin');await admin.locator('.nav-secondary summary').click();await button(admin,'会话管理').click();await admin.getByRole('heading',{name:'会话管理',exact:true,level:1}).waitFor();
 await admin.getByText('管理员会话管理合成',{exact:true}).click();await admin.getByRole('link',{name:'在助手中打开',exact:true}).waitFor();assert.equal(await admin.locator('#conversation-question').count(),0);
 await admin.locator('.conversation-evidence button').first().click();await admin.locator('.citation-reader .source-viewer').waitFor();await button(admin.locator('.citation-reader'),'放大原件').waitFor();await admin.keyboard.press('Escape');
 note('后台会话管理的引用也接入同一阅读核心');
 await button(admin,'会话操作').click();await admin.getByText('导出会话',{exact:true}).waitFor();await admin.keyboard.press('Escape');
 await admin.getByRole('link',{name:'在助手中打开',exact:true}).click();await admin.waitForURL('**/workspace/chat/'+managed.id);
 note('会话管理保留导出和治理操作，继续对话返回同一助手，没有第二个提问输入区');assert.deepEqual(errors,[]);
}
main().catch(async e=>{failure=clean(e);console.log('FAIL '+failure);await page?.screenshot({path:path.join(run,'failure.png')}).catch(()=>{});}).finally(async()=>{
 await browser?.close();await Promise.all(contexts.map(c=>c.http?c.http.dispose():c.dispose()));if(server)await new Promise(r=>server.httpServer.close(r));
 const result={round:137,status:failure?'failed':'passed',checks,error:failure,browserErrors:errors,externalModelCalls:0,formalAcceptanceAdded:0,syntheticOnly:true,recordedAt:new Date().toISOString()};
 fs.writeFileSync(path.join(root,'docs/evidence/shared-reader-e2e-summary.json'),JSON.stringify(result,null,2)+'\n');if(failure)process.exitCode=1;
});
