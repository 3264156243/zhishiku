param([ValidateSet(1,2,3)][int]$Case=1, [switch]$Snapshots, [switch]$Migration, [switch]$Targets, [switch]$Library, [switch]$LibrarySnapshots, [switch]$AlternateTarget)
$ErrorActionPreference='Stop'
$projectRoot=Split-Path -Parent $PSScriptRoot
$localDir=Join-Path $projectRoot '.local'
foreach($port in @(8081,5174,8849)){if(Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue){throw "隔离验收端口 $port 已占用"}}
$javaHome='D:\APP\java\java_21'
$env:JAVA_HOME=$javaHome
$maven=Join-Path $javaHome 'bin/apache-maven-3.9.9/bin/mvn.cmd'
$node=(Get-Command node.exe -ErrorAction Stop).Source
# Fail before resetting fixtures when the browser dependency is unavailable.
$playwrightModule=if($env:PLAYWRIGHT_MODULE){$env:PLAYWRIGHT_MODULE}else{'playwright'}
Push-Location (Join-Path $projectRoot 'tools')
try {
    & $node -e 'require(process.argv[1])' $playwrightModule *> $null
    if($LASTEXITCODE -ne 0){throw '缺少Playwright依赖：请安装tools/package.json中的依赖，或设置PLAYWRIGHT_MODULE指向可用模块。尚未重置测试数据。'}
}finally{Pop-Location}
$fixtureDir=Join-Path $localDir ('index-acceptance-'+[Guid]::NewGuid().ToString('N'))
$pfx=Join-Path $fixtureDir 'provider.p12'
$frontendProcess=$null
Push-Location $projectRoot
try {
    & py -3.13 -X utf8 tools/prepare_e2e.py --index-jobs
    if($LASTEXITCODE -ne 0){throw '隔离数据库准备失败'}
    [IO.Directory]::CreateDirectory($fixtureDir) | Out-Null
    & (Join-Path $javaHome 'bin/keytool.exe') -genkeypair -alias fixture -keyalg RSA -keysize 2048 -validity 1 -dname 'CN=localhost' -ext 'SAN=ip:127.0.0.1' -storetype PKCS12 -keystore $pfx -storepass fixture-only -keypass fixture-only *> (Join-Path $localDir 'round83-certificate.log')
    if($LASTEXITCODE -ne 0){throw '本机TLS夹具证书生成失败'}
    $env:INDEX_ACCEPTANCE_PFX=$pfx
    $env:INDEX_ACCEPTANCE_CASE=[string]$Case
    if($Snapshots){$env:INDEX_SNAPSHOT_E2E='1'}
    if($Migration){$env:INDEX_MIGRATION_E2E='1'}
    if($Targets){$env:INDEX_TARGET_E2E='1'}
    if($Library){$env:INDEX_LIBRARY_E2E='1'}
    if($LibrarySnapshots){$env:INDEX_LIBRARY_SNAPSHOT_E2E='1'}
    $fixtureLibrary=(Get-Content -LiteralPath (Join-Path $localDir 'e2e-index-library-id') -Raw).Trim()
    if($fixtureLibrary -notmatch '^[1-9][0-9]*$'){throw '隔离知识库标识无效'}
    $env:INDEX_ACCEPTANCE_LIBRARY=$fixtureLibrary
    if($AlternateTarget){$env:INDEX_MIGRATION_BUILD_LIBRARY=$fixtureLibrary}
    $vite=Join-Path $projectRoot 'frontend/node_modules/vite/bin/vite.js'
    $frontendProcess=Start-Process -FilePath $node -ArgumentList ('"'+$vite+'"'),'--host','127.0.0.1','--mode','e2e','--port','5174' -WorkingDirectory (Join-Path $projectRoot 'frontend') -WindowStyle Hidden -RedirectStandardOutput (Join-Path $localDir 'round83-frontend.log') -RedirectStandardError (Join-Path $localDir 'round83-frontend-error.log') -PassThru
    $ready=$false
    for($attempt=0;$attempt -lt 40;$attempt++){
        try{if((Invoke-WebRequest 'http://127.0.0.1:5174' -UseBasicParsing -TimeoutSec 1).StatusCode -eq 200){$ready=$true;break}}catch{}
        Start-Sleep -Milliseconds 200
    }
    if(!$ready){throw '网页验收服务未就绪'}
    Push-Location (Join-Path $projectRoot 'backend')
    try {
        & $maven -B '-Dtest=EmbeddingIndexAcceptanceTest' test *> (Join-Path $localDir "round83-case$Case-mysql.log")
        if($LASTEXITCODE -ne 0){throw "TC-024-0$Case 验收失败，请检查私密日志"}
    }finally{Pop-Location}
    Write-Output "TC-024-0$Case completed against isolated MySQL, HTTP/browser and local TLS model fixture."
}finally{
    if($frontendProcess -and !$frontendProcess.HasExited){
        $live=Get-CimInstance Win32_Process -Filter "ProcessId=$($frontendProcess.Id)" -ErrorAction SilentlyContinue
        if($live -and $live.CommandLine.Contains($projectRoot)){Stop-Process -Id $frontendProcess.Id}
    }
    Remove-Item Env:INDEX_ACCEPTANCE_PFX,Env:INDEX_ACCEPTANCE_CASE,Env:INDEX_ACCEPTANCE_LIBRARY,Env:INDEX_SNAPSHOT_E2E,Env:INDEX_MIGRATION_E2E,Env:INDEX_TARGET_E2E,Env:INDEX_LIBRARY_E2E -ErrorAction SilentlyContinue
    Remove-Item Env:INDEX_LIBRARY_SNAPSHOT_E2E -ErrorAction SilentlyContinue
    Remove-Item Env:INDEX_MIGRATION_BUILD_LIBRARY -ErrorAction SilentlyContinue
    if(Test-Path -LiteralPath $pfx){Remove-Item -LiteralPath $pfx}
    if(Test-Path -LiteralPath $fixtureDir){Remove-Item -LiteralPath $fixtureDir}
    Pop-Location
}
