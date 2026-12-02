param([ValidateSet('e2e.cjs','enterprise-e2e.cjs','processing-e2e.cjs','content-management-e2e.cjs','revision-processing-e2e.cjs','version-governance-e2e.cjs','search-e2e.cjs','search-workspace-e2e.cjs','knowledge-workspace-e2e.cjs','upload-capacity-e2e.cjs','metadata-search-e2e.cjs','governance-tasks-e2e.cjs','download-admission-e2e.cjs','metadata-history-e2e.cjs','classification-history-e2e.cjs','reminder-policy-e2e.cjs','personal-workspace-e2e.cjs','conversations-e2e.cjs','note-organization-e2e.cjs','note-submission-e2e.cjs','conversation-feedback-e2e.cjs','conversation-evidence-e2e.cjs','conversation-citation-e2e.cjs','note-writing-e2e.cjs','prompt-templates-e2e.cjs','model-configuration-e2e.cjs','model-usage-e2e.cjs','api-credentials-e2e.cjs','credential-acceptance-e2e.cjs','api-writes-e2e.cjs','open-knowledge-acceptance-e2e.cjs','api-conversations-e2e.cjs','open-model-fault-e2e.cjs','query-rewrite-e2e.cjs','knowledge-assistant-e2e.cjs','webhooks-e2e.cjs','webhook-acceptance-e2e.cjs','connectors-e2e.cjs','department-sharing-e2e.cjs','document-share-e2e.cjs','document-comments-e2e.cjs','review-center-e2e.cjs','pilot-document-flow-e2e.cjs','workspace-experience-e2e.cjs','reader-collaboration-e2e.cjs','reader-workspace-e2e.cjs','access-governance-e2e.cjs','knowledge-statistics-e2e.cjs','knowledge-quality-e2e.cjs','evaluation-permission-e2e.cjs','evaluation-answer-e2e.cjs','real-answer-e2e.cjs','managed-answer-e2e.cjs','scoped-answer-e2e.cjs','embedding-hybrid-e2e.cjs','conversation-export-acceptance-e2e.cjs','library-archive-acceptance-e2e.cjs','personal-search-acceptance-e2e.cjs','scoped-search-filters-acceptance-e2e.cjs','organization-import-acceptance-e2e.cjs','directory-sync-e2e.cjs','directory-sync-ui-e2e.cjs','offboarding-acceptance-e2e.cjs','web-generation-e2e.cjs','conversation-stream-e2e.cjs','conversation-context-e2e.cjs','asset-lifecycle-e2e.cjs','asset-import-e2e.cjs','parse-pages-e2e.cjs','review-reminder-e2e.cjs','retention-hold-e2e.cjs','revision-acceptance-e2e.cjs','revision-reader-e2e.cjs','recycle-lifecycle-e2e.cjs','document-purge-e2e.cjs','purge-ledger-e2e.cjs','purge-ledger-worker-e2e.cjs','recycle-acceptance-e2e.cjs','embedding-jobs-e2e.cjs','embedding-batch-e2e.cjs')][string]$Script='e2e.cjs', [switch]$LiveQueryRewrite)
$ErrorActionPreference='Stop'
$projectRoot=Split-Path -Parent $PSScriptRoot
$backendDir=Join-Path $projectRoot 'backend'
$frontendDir=Join-Path $projectRoot 'frontend'
$localDir=Join-Path $projectRoot '.local'
foreach($port in @(8081,5174,8089)){if(Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue){throw "隔离测试端口 $port 已占用，请先停止旧测试服务。"}}
$javaHome=if($env:JAVA_HOME){$env:JAVA_HOME}else{'D:\APP\java\java_21'}
$nodeExe=(Get-Command node.exe -ErrorAction Stop).Source
Push-Location $projectRoot
try{
    & py -3.13 tools/configure-processor.py
    if($LASTEXITCODE -ne 0){throw '文档服务配置失败'}
    $queryRewrite=$Script -eq 'query-rewrite-e2e.cjs'
    $knowledgeAssistant=$Script -eq 'knowledge-assistant-e2e.cjs'
    $questionAssistant=$queryRewrite -or $knowledgeAssistant
    $embedding=$Script -in @('embedding-hybrid-e2e.cjs','conversation-context-e2e.cjs') -or ($knowledgeAssistant -and $LiveQueryRewrite)
    $syntheticAnswer=$Script -eq 'open-model-fault-e2e.cjs' -or ($questionAssistant -and !$LiveQueryRewrite)
    if($embedding -and !$env:EMBEDDING_API_KEY){throw '请先配置测试用向量模型密钥。'}
    $realAnswer=$Script -in @('real-answer-e2e.cjs','embedding-hybrid-e2e.cjs','conversation-context-e2e.cjs') -or ($questionAssistant -and $LiveQueryRewrite)
    $managedAnswer=$Script -in @('managed-answer-e2e.cjs','scoped-answer-e2e.cjs')
    if($embedding){ & py -3.13 tools/prepare_e2e.py --real-answer --embedding }
    elseif($realAnswer){ & py -3.13 tools/prepare_e2e.py --real-answer }
    elseif($syntheticAnswer){ & py -3.13 tools/prepare_e2e.py --synthetic-answer }
    elseif($managedAnswer){ & py -3.13 tools/prepare_e2e.py --managed-answer }
    elseif($Script -in @('embedding-jobs-e2e.cjs','embedding-batch-e2e.cjs')){ & py -3.13 tools/prepare_e2e.py --index-jobs }
    else { & py -3.13 tools/prepare_e2e.py }
    if($LASTEXITCODE -ne 0){throw '隔离数据准备失败'}
    $jarPath=Join-Path $backendDir 'target/knowledge-backend-0.1.0-SNAPSHOT.jar'
    $vitePath=Join-Path $frontendDir 'node_modules/vite/bin/vite.js'
    $processorDir=Join-Path $projectRoot 'processor'
    $parserScript=Join-Path $processorDir 'run_server.py'
    $processorProcess=Start-Process -FilePath (Join-Path $processorDir '.venv/Scripts/python.exe') -ArgumentList ('"'+$parserScript+'"'),'--port','8089' -WorkingDirectory $processorDir -WindowStyle Hidden -RedirectStandardOutput (Join-Path $localDir 'e2e-processor.log') -RedirectStandardError (Join-Path $localDir 'e2e-processor-error.log') -PassThru
    $backendArgs=@('--server.port=8081','--spring.config.import=optional:file:../.local/e2e.properties','--knowledge.answer.provider=mock','--knowledge.answer.management-enabled=false','--knowledge.purge.cleanup-enabled=false')
    if($realAnswer){
        $testLibrary=(Get-Content -LiteralPath (Join-Path $localDir 'e2e-answer-library-id') -Raw).Trim()
        if($testLibrary -notmatch '^[1-9][0-9]*$'){throw 'Synthetic fixture library id is invalid'}
        $backendArgs=@('--server.port=8081','--spring.config.import=optional:file:../.local/e2e.properties,file:../.local/answer-provider.properties','--knowledge.answer.management-enabled=false',"--knowledge.answer.library-id=$testLibrary")
    }
    elseif($managedAnswer){
        $backendArgs=@('--server.port=8081','--spring.config.import=optional:file:../.local/e2e.properties,file:../.local/e2e-managed-answer.properties','--knowledge.answer.provider=mock','--knowledge.answer.management-enabled=true')
    }
    if($Script -in @('embedding-jobs-e2e.cjs','embedding-batch-e2e.cjs')){
        $indexLibrary=(Get-Content -LiteralPath (Join-Path $localDir 'e2e-index-library-id') -Raw).Trim()
        if($indexLibrary -notmatch '^[1-9][0-9]*$'){throw 'Invalid isolated index library'}
        # No external model requests: runner disabled; queue execution is covered by synthetic JUnit tests.
        $backendArgs+="--knowledge.embedding.test-library-id=$indexLibrary",'--knowledge.embedding.api-key=fixture-not-used','--knowledge.tasks.enabled=false'
    }
    if($embedding){
        if($knowledgeAssistant){
            $embeddingLibraries=$testLibrary
        } else {
            $embeddingLibraries=(Get-Content -LiteralPath (Join-Path $localDir 'e2e-embedding-library-ids') -Raw).Trim()
            if($embeddingLibraries -notmatch '^[1-9][0-9]*,[1-9][0-9]*$'){throw 'Synthetic embedding library IDs are invalid'}
        }
        $backendArgs+="--knowledge.embedding.test-library-ids=$embeddingLibraries"
    }
    if($Script -in @('document-purge-e2e.cjs','purge-ledger-e2e.cjs','purge-ledger-worker-e2e.cjs')){$backendArgs+='--knowledge.tasks.enabled=false'}
    if($Script -eq 'asset-lifecycle-e2e.cjs'){$backendArgs+='--knowledge.tasks.enabled=false'}
    $jvmArgs=@('-Dfile.encoding=UTF-8')
    if($syntheticAnswer){
        if(Get-NetTCPConnection -State Listen -LocalPort 8848 -ErrorAction SilentlyContinue){throw '合成模型端口 8848 已占用'}
        $testLibrary=(Get-Content -LiteralPath (Join-Path $localDir 'e2e-answer-library-id') -Raw).Trim()
        if($testLibrary -notmatch '^[1-9][0-9]*$'){throw 'Synthetic fixture library id is invalid'}
        $fixtureDir=Join-Path $localDir ('open-model-' + [Guid]::NewGuid().ToString('N'))
        [IO.Directory]::CreateDirectory($fixtureDir) | Out-Null
        $pfx=Join-Path $fixtureDir 'provider.p12'
        $cert=Join-Path $fixtureDir 'provider.cer'
        $trust=Join-Path $fixtureDir 'trust.p12'
        $keytool=Join-Path $javaHome 'bin/keytool.exe'
        & $keytool -genkeypair -alias fixture -keyalg RSA -keysize 2048 -validity 1 -dname 'CN=localhost' -ext 'SAN=ip:127.0.0.1' -storetype PKCS12 -keystore $pfx -storepass fixture-only -keypass fixture-only
        if($LASTEXITCODE -ne 0){throw '合成模型证书生成失败'}
        & $keytool -exportcert -alias fixture -keystore $pfx -storepass fixture-only -file $cert
        if($LASTEXITCODE -ne 0){throw '合成模型证书导出失败'}
        & $keytool -importcert -noprompt -alias fixture -storetype PKCS12 -keystore $trust -storepass fixture-only -file $cert
        if($LASTEXITCODE -ne 0){throw '合成模型证书导入失败'}
        $env:ZHIXU_TEST_PROVIDER_PFX=$pfx
        $jvmArgs+= ('"-Djavax.net.ssl.trustStore='+$trust+'"'),'-Djavax.net.ssl.trustStorePassword=fixture-only','-Djavax.net.ssl.trustStoreType=PKCS12'
        $backendArgs=@('--server.port=8081','--spring.config.import=file:../.local/e2e.properties',
            '--knowledge.answer.provider=chat','--knowledge.answer.management-enabled=false',
            "--knowledge.answer.library-id=$testLibrary",'--knowledge.answer.base-url=https://127.0.0.1:8848/v1',
            '--knowledge.answer.model=fixture-model','--knowledge.answer.api-key=fixture-only','--knowledge.answer.timeout-seconds=5')
    }
    if($Script -eq 'conversation-export-acceptance-e2e.cjs'){
        $runtimeTemp=Join-Path $localDir 'conversation-export-runtime-temp'
        [IO.Directory]::CreateDirectory($runtimeTemp) | Out-Null
        $jvmArgs+=('"-Djava.io.tmpdir='+$runtimeTemp+'"')
    }
    if($questionAssistant){$backendArgs+='--knowledge.answer.query-rewrite-enabled=true'}
    if($knowledgeAssistant -and $LiveQueryRewrite){$env:ZHIXU_ASSISTANT_LIVE='1'}
    $backendProcess=Start-Process -FilePath (Join-Path $javaHome 'bin/java.exe') -ArgumentList ($jvmArgs + @('-jar',('"'+$jarPath+'"')) + $backendArgs) -WorkingDirectory $backendDir -WindowStyle Hidden -RedirectStandardOutput (Join-Path $localDir 'e2e-backend.log') -RedirectStandardError (Join-Path $localDir 'e2e-backend-error.log') -PassThru
    $frontendProcess=Start-Process -FilePath $nodeExe -ArgumentList ('"'+$vitePath+'"'),'--host','127.0.0.1','--mode','e2e','--port','5174' -WorkingDirectory $frontendDir -WindowStyle Hidden -RedirectStandardOutput (Join-Path $localDir 'e2e-frontend.log') -RedirectStandardError (Join-Path $localDir 'e2e-frontend-error.log') -PassThru
    $ready=$false
    for($attempt=0;$attempt -lt 40;$attempt++){
        try{ $health=Invoke-WebRequest -Uri 'http://127.0.0.1:8081/actuator/health' -UseBasicParsing -TimeoutSec 2; $front=Invoke-WebRequest -Uri 'http://127.0.0.1:5174' -UseBasicParsing -TimeoutSec 2; if($health.StatusCode -eq 200 -and $front.StatusCode -eq 200){$ready=$true;break} }catch{}
        Start-Sleep -Milliseconds 500
    }
    if(!$ready){throw '隔离测试服务未就绪，检查.local日志'}
    if($Script -in @('processing-e2e.cjs','revision-processing-e2e.cjs','asset-import-e2e.cjs','parse-pages-e2e.cjs','pilot-document-flow-e2e.cjs','library-archive-acceptance-e2e.cjs','open-knowledge-acceptance-e2e.cjs','webhook-acceptance-e2e.cjs','revision-acceptance-e2e.cjs','revision-reader-e2e.cjs')){
        Push-Location $processorDir
        try{
            & (Join-Path $processorDir '.venv/Scripts/python.exe') -c "from pathlib import Path; from test_parsing import make_fixtures; folder=Path('../.local/parser-fixtures'); folder.mkdir(exist_ok=True); make_fixtures(folder)"
            if($LASTEXITCODE -ne 0){throw '文档样本准备失败'}
        }finally{Pop-Location}
    }
    if($Script -eq 'conversation-citation-e2e.cjs','note-writing-e2e.cjs','prompt-templates-e2e.cjs'){
        & (Join-Path $processorDir '.venv/Scripts/python.exe') (Join-Path $PSScriptRoot 'make-citation-fixtures.py')
        if($LASTEXITCODE -ne 0){throw '引用定位样本准备失败'}
    }
    if($Script -eq 'reader-workspace-e2e.cjs'){
        & (Join-Path $processorDir '.venv/Scripts/python.exe') (Join-Path $PSScriptRoot 'make-reader-fixtures.py')
        if($LASTEXITCODE -ne 0){throw '阅读器样本准备失败'}
    }
    if($Script -eq 'parse-pages-e2e.cjs' -and $env:PARSE_ACCEPTANCE_CASE -eq '3'){Stop-Process -Id $processorProcess.Id}
    if($Script -eq 'revision-acceptance-e2e.cjs' -and $env:REVISION_ACCEPTANCE_CASE -eq '2'){
        & (Join-Path $processorDir '.venv/Scripts/python.exe') (Join-Path $PSScriptRoot 'make-revision-interruption.py')
        if($LASTEXITCODE -ne 0){throw '修订中断样本准备失败'}
        $env:ZHIXU_REVISION_PROCESSOR_PID="$($processorProcess.Id)"
    }
    & $nodeExe (Join-Path $PSScriptRoot $Script)
    if($LASTEXITCODE -ne 0){throw '浏览器验证失败'}
}finally{
    Remove-Item Env:ZHIXU_REVISION_PROCESSOR_PID -ErrorAction SilentlyContinue
    if($knowledgeAssistant -and $LiveQueryRewrite){Remove-Item Env:ZHIXU_ASSISTANT_LIVE -ErrorAction SilentlyContinue}
    if($syntheticAnswer){
        Remove-Item Env:ZHIXU_TEST_PROVIDER_PFX -ErrorAction SilentlyContinue
        foreach($fixtureFile in @($pfx,$cert,$trust)){
            if($fixtureFile -and (Test-Path -LiteralPath $fixtureFile)){Remove-Item -LiteralPath $fixtureFile}
        }
        if($fixtureDir -and (Test-Path -LiteralPath $fixtureDir)){Remove-Item -LiteralPath $fixtureDir}
    }
    foreach($serviceProcess in @($backendProcess,$frontendProcess,$processorProcess)){
        if($serviceProcess -and !$serviceProcess.HasExited){
            $live=Get-CimInstance Win32_Process -Filter "ProcessId=$($serviceProcess.Id)" -ErrorAction SilentlyContinue
            if($live -and $live.CommandLine.Contains($projectRoot)){Stop-Process -Id $serviceProcess.Id}
        }
    }
    Pop-Location
}
