$ErrorActionPreference='Stop'
$projectRoot=Split-Path -Parent $PSScriptRoot
foreach($kind in @('ledger','backend','frontend','processor')){
    $pidFile=Join-Path $projectRoot ".local/$kind.pid"
    if(!(Test-Path -LiteralPath $pidFile)){continue}
    $serviceId=[int](Get-Content -LiteralPath $pidFile -Raw)
    $process=Get-CimInstance Win32_Process -Filter "ProcessId=$serviceId" -ErrorAction SilentlyContinue
    $pattern=if($kind -eq 'ledger'){'*tools/purge-ledger-worker.py*'}elseif($kind -eq 'backend'){'*knowledge-backend-0.1.0-SNAPSHOT.jar*'}elseif($kind -eq 'frontend'){'*node_modules/vite/bin/vite.js*'}else{'*processor/run_server.py*'}
    if($process -and $process.CommandLine.Replace('\','/') -like $pattern -and $process.CommandLine.Contains($projectRoot)){Stop-Process -Id $serviceId;Write-Output "已停止 $kind 开发进程"}
    elseif($process){throw "进程 $serviceId 与项目记录不符，未停止。"}
    Remove-Item -LiteralPath $pidFile
}
