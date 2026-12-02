$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$vars=@('KNOWLEDGE_CONNECTOR_DIRECTORY','KNOWLEDGE_CONNECTOR_LIBRARYID','KNOWLEDGE_CONNECTOR_SOURCEID')
$previous=@{}
foreach ($name in $vars) { $previous[$name]=[Environment]::GetEnvironmentVariable($name,'Process') }
Push-Location $root
try {
    $fixture=New-Item -ItemType Directory -Path (Join-Path $root ('.local/connector-fixture-'+[Guid]::NewGuid().ToString('N')))
    $libraryId=@'
import os
import subprocess
from pathlib import Path

config = dict(line.split('=', 1) for line in Path('.local/test.properties').read_text(encoding='utf-8').splitlines() if '=' in line)
if config['spring.datasource.url'].split('?', 1)[0] != 'jdbc:mysql://127.0.0.1:3306/zhixu_security_test':
    raise SystemExit('Refusing database outside the dedicated MySQL test schema')
query = subprocess.run(
    [r'C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe', '--host=127.0.0.1', '--port=3306',
     '--user='+config['spring.datasource.username'], '--database=zhixu_security_test', '--batch', '--skip-column-names'],
    input="SET SESSION information_schema_stats_expiry=0; SELECT AUTO_INCREMENT FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='knowledge_library';",
    encoding='utf-8', capture_output=True, env=dict(os.environ, MYSQL_PWD=config['spring.datasource.password']))
if query.returncode or not query.stdout.strip().isdigit():
    raise SystemExit('Could not resolve the next isolated fixture library ID')
print(query.stdout.strip())
'@ | py -3.13 -
    if ($LASTEXITCODE -ne 0) { throw '隔离知识库编号准备失败' }
    $env:KNOWLEDGE_CONNECTOR_DIRECTORY=$fixture.FullName
    $env:KNOWLEDGE_CONNECTOR_LIBRARYID=$libraryId
    $env:KNOWLEDGE_CONNECTOR_SOURCEID='policy-fixture'
    & ./tools/run-e2e.ps1 -Script connectors-e2e.cjs
} finally {
    foreach ($name in $vars) {
        if ($null -eq $previous[$name]) {
            Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue
        } else {
            [Environment]::SetEnvironmentVariable($name,$previous[$name],'Process')
        }
    }
    if ($fixture) {
        foreach ($name in @('changes.json','policy.txt')) {
            $file=Join-Path $fixture.FullName $name
            if (Test-Path -LiteralPath $file -PathType Leaf) { Remove-Item -LiteralPath $file }
        }
        Remove-Item -LiteralPath $fixture.FullName
    }
    Pop-Location
}
