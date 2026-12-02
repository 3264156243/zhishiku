param([switch]$Build)
$ErrorActionPreference='Stop'
$projectRoot=Split-Path -Parent $PSScriptRoot
$localDir=Join-Path $projectRoot '.local'
if(!(Test-Path -LiteralPath (Join-Path $localDir 'application.properties'))){throw '请先完成本机数据库配置，参见 README.md。'}
$backendDir=Join-Path $projectRoot 'backend'
$frontendDir=Join-Path $projectRoot 'frontend'
$javaHome=$env:JAVA_HOME
if(!$javaHome -and (Test-Path -LiteralPath 'D:\APP\java\java_21')){$javaHome='D:\APP\java\java_21'}
if(!$javaHome){throw '请设置当前终端的 JAVA_HOME 指向JDK21。'}
$javaExe=Join-Path $javaHome 'bin\java.exe'
$mavenCommand=Get-Command mvn.cmd -ErrorAction SilentlyContinue
$mavenExe=if($mavenCommand){$mavenCommand.Source}else{Join-Path $javaHome 'bin\apache-maven-3.9.9\bin\mvn.cmd'}
$nodeExe=(Get-Command node.exe -ErrorAction Stop).Source
if($Build){
    $env:JAVA_HOME=$javaHome
    Push-Location $backendDir
    try{ & $mavenExe -B verify; if($LASTEXITCODE -ne 0){throw '后端验证失败'} }finally{Pop-Location}
    Push-Location $frontendDir
    try{ & npm.cmd ci --no-fund; if($LASTEXITCODE -ne 0){throw '前端依赖安装失败'}; & npm.cmd run build; if($LASTEXITCODE -ne 0){throw '前端构建失败'} }finally{Pop-Location}
}
if(!(Test-Path -LiteralPath (Join-Path $backendDir 'target\knowledge-backend-0.1.0-SNAPSHOT.jar'))){throw '请先使用 -Build 构建项目。'}
if(!(Test-Path -LiteralPath (Join-Path $frontendDir 'node_modules\vite\bin\vite.js'))){throw '前端依赖未安装，请使用 -Build。'}
foreach($port in @(8080,5173,8088)){if(Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue){throw "端口 $port 已占用；请先停止现有开发进程。"}}
$processorDir=Join-Path $projectRoot 'processor'
$pythonExe=Join-Path $processorDir '.venv/Scripts/python.exe'
if(!(Test-Path -LiteralPath $pythonExe)){throw '请先安装文档处理依赖，参见README。'}
if(!(Test-Path -LiteralPath (Join-Path $localDir 'processor.token'))){throw '请先运行 tools/configure-processor.py。'}
$ledgerSettings=Join-Path $localDir 'purge-ledger-worker.json'
$ledgerVault=$null
if(Test-Path -LiteralPath $ledgerSettings){
    $ledgerVault=(Get-Content -LiteralPath $ledgerSettings -Raw -Encoding UTF8 | ConvertFrom-Json).vault
    if(!$ledgerVault -or $ledgerVault -match '["\r\n]'){throw '台账同步目录配置无效'}
    $ledgerPidFile=Join-Path $localDir 'ledger.pid'
    if(Test-Path -LiteralPath $ledgerPidFile){
        $ledgerExistingId=[int](Get-Content -LiteralPath $ledgerPidFile -Raw)
        if(Get-Process -Id $ledgerExistingId -ErrorAction SilentlyContinue){throw '台账同步进程仍在运行，请先停止本项目服务。'}
    }
}
$parserScript=Join-Path $processorDir 'run_server.py'
$processorProcess=Start-Process -FilePath $pythonExe -ArgumentList ('"'+$parserScript+'"'),'--port','8088' -WorkingDirectory $processorDir -WindowStyle Hidden -RedirectStandardOutput (Join-Path $localDir 'processor.log') -RedirectStandardError (Join-Path $localDir 'processor-error.log') -PassThru
$processorProcess.Id | Set-Content -LiteralPath (Join-Path $localDir 'processor.pid')
$jarPath=Join-Path $backendDir 'target/knowledge-backend-0.1.0-SNAPSHOT.jar'
$backendProcess=Start-Process -FilePath $javaExe -ArgumentList '-Dfile.encoding=UTF-8','-jar',('"'+$jarPath+'"') -WorkingDirectory $backendDir -WindowStyle Hidden -RedirectStandardOutput (Join-Path $localDir 'backend.log') -RedirectStandardError (Join-Path $localDir 'backend-error.log') -PassThru
$backendProcess.Id | Set-Content -LiteralPath (Join-Path $localDir 'backend.pid')
$vitePath=Join-Path $frontendDir 'node_modules/vite/bin/vite.js'
$frontendProcess=Start-Process -FilePath $nodeExe -ArgumentList ('"'+$vitePath+'"'),'--host','127.0.0.1' -WorkingDirectory $frontendDir -WindowStyle Hidden -RedirectStandardOutput (Join-Path $localDir 'frontend.log') -RedirectStandardError (Join-Path $localDir 'frontend-error.log') -PassThru
$frontendProcess.Id | Set-Content -LiteralPath (Join-Path $localDir 'frontend.pid')
if($ledgerVault){
    $workerScript=Join-Path $projectRoot 'tools/purge-ledger-worker.py'
    $workerConfig=Join-Path $localDir 'application.properties'
    $ledgerProcess=Start-Process -FilePath $pythonExe -ArgumentList ('"'+$workerScript+'"'),'--config',('"'+$workerConfig+'"'),'--vault',('"'+$ledgerVault+'"') -WorkingDirectory $projectRoot -WindowStyle Hidden -RedirectStandardOutput (Join-Path $localDir 'ledger-worker.log') -RedirectStandardError (Join-Path $localDir 'ledger-worker-error.log') -PassThru
    $ledgerProcess.Id | Set-Content -LiteralPath (Join-Path $localDir 'ledger.pid')
}
Write-Output '开发服务已启动，打开 http://127.0.0.1:5173；首次登录信息见 .local/首次登录.md。'
Write-Output '后台初始化需要数秒；日志位于 .local。此入口仅用于本机开发。'
