$ErrorActionPreference='Stop'
$projectRoot=Split-Path -Parent $PSScriptRoot
$configFile=Join-Path $projectRoot '.local/test.properties'
if(!(Test-Path -LiteralPath $configFile)){throw '请先初始化独立测试库：tools/init_database.py --test，不能使用开发库运行清理测试。'}
$config=@{}
Get-Content -LiteralPath $configFile | ForEach-Object {if($_ -match '^([^#=]+)=(.*)$'){$config[$matches[1]]=$matches[2]}}
$mapping=@{TEST_DB_URL='spring.datasource.url';TEST_DB_USER='spring.datasource.username';TEST_DB_PASSWORD='spring.datasource.password';TEST_MIGRATION_USER='spring.flyway.user';TEST_MIGRATION_PASSWORD='spring.flyway.password'}
$oldValues=@{}
try{
    foreach($name in $mapping.Keys){$oldValues[$name]=[Environment]::GetEnvironmentVariable($name,'Process');[Environment]::SetEnvironmentVariable($name,$config[$mapping[$name]],'Process')}
    if(!$env:JAVA_HOME){$env:JAVA_HOME='D:\APP\java\java_21'}
    $maven=(Get-Command mvn.cmd -ErrorAction SilentlyContinue).Source
    if(!$maven){$maven=Join-Path $env:JAVA_HOME 'bin/apache-maven-3.9.9/bin/mvn.cmd'}
    Push-Location (Join-Path $projectRoot 'backend')
    try { & $maven -B test; if($LASTEXITCODE -ne 0){throw 'MySQL隔离测试失败'} } finally {Pop-Location}
}finally{foreach($name in $mapping.Keys){[Environment]::SetEnvironmentVariable($name,$oldValues[$name],'Process')}}
