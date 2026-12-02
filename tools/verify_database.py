import json
import datetime
import os
import subprocess
from pathlib import Path

root = Path(__file__).resolve().parents[1]
config = dict(line.split('=',1) for line in (root/'.local/application.properties').read_text(encoding='utf-8').splitlines() if '=' in line)
def query(sql):
    result=subprocess.run([r'C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe','--host=127.0.0.1','--port=3306','--user='+config['spring.datasource.username'],'--database=zhixu_dev','--batch','--skip-column-names'],input=sql,encoding='utf-8',capture_output=True,env=dict(os.environ,MYSQL_PWD=config['spring.datasource.password']))
    if result.returncode: raise SystemExit('Project database verification failed; secrets suppressed.')
    return result.stdout.strip()
grants=query('SHOW GRANTS FOR CURRENT_USER;')
assert all(word not in grants.upper() for word in ['ALL PRIVILEGES','CREATE','ALTER','DROP','GRANT OPTION'])
assert 'SELECT, INSERT, UPDATE, DELETE' in grants and '`zhixu_dev`.*' in grants
version=query('SELECT VERSION();')
schema=query('SELECT DATABASE(),@@character_set_database,@@collation_database;')
assert 'utf8mb4' in schema
migration_root = root / 'backend/src/main/resources/db'
migrations = len(list((migration_root / 'migration').glob('V*__*.sql'))) + len(list((migration_root / 'vendor/mysql').glob('V*__*.sql')))
assert query('SELECT COUNT(*) FROM flyway_schema_history WHERE success=1;')==str(migrations)
assert query("SELECT COUNT(*) FROM app_user WHERE LEFT(username,3)='qa_';")=='0', 'Browser fixture accounts detected in development database'
files=subprocess.check_output(['git','-c','core.quotepath=false','ls-files','--others','--exclude-standard'],cwd=root,encoding='utf-8').splitlines()
secret_values=[value for key,value in config.items() if ('password' in key or 'token' in key) and len(value)>12]
for relative in files:
    path=root/relative
    if path.suffix.lower() in {'.png','.jpg','.zip'}: continue
    data=path.read_bytes()
    assert not any(value.encode() in data for value in secret_values), 'Secret detected in source; details suppressed'
out={'date':datetime.date.today().isoformat(),'recordedAt':datetime.datetime.now().astimezone().isoformat(),'mysqlVersion':version,'database':'zhixu_dev','migrationsApplied':migrations,'checks':{'runtimeAccountDmlOnly':True,'utf8mb4':True,'migrationsApplied':True,'noBrowserFixtureAccounts':True,'sourceContainsNoLocalGeneratedPasswords':True},'productionReadiness':'not evaluated'}
(root/'docs/evidence').mkdir(exist_ok=True)
(root/'docs/evidence/database-checks.json').write_text(json.dumps(out,ensure_ascii=False,indent=2),encoding='utf-8')
print('Database permission, migration, encoding, fixture isolation and source secret checks passed.')
