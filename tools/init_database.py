"""One-time local provisioning. Never prints database or bootstrap passwords."""
import os
import secrets
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TEST = '--test' in sys.argv
DATABASE = 'zhixu_security_test' if TEST else 'zhixu_dev'
APP_USER = 'zhixu_test' if TEST else 'zhixu_app'
MIGRATION_USER = 'zhixu_test_migrate' if TEST else 'zhixu_migrate'
CONFIG_NAME = 'test.properties' if TEST else 'application.properties'
MYSQL = Path(os.environ.get('MYSQL_CLIENT', r'C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe'))
ROOT_PASSWORD = os.environ.get('KNOWLEDGE_MYSQL_ROOT_PASSWORD')
if not ROOT_PASSWORD:
    raise SystemExit('Set KNOWLEDGE_MYSQL_ROOT_PASSWORD for this process only.')
env = dict(os.environ, MYSQL_PWD=ROOT_PASSWORD)
env.pop('KNOWLEDGE_MYSQL_ROOT_PASSWORD', None)

def query(sql):
    result = subprocess.run([str(MYSQL), '--host=127.0.0.1', '--port=3306', '--user=root',
                             '--batch', '--skip-column-names', '--default-character-set=utf8mb4'],
                            input=sql, encoding='utf-8', capture_output=True, env=env)
    if result.returncode:
        raise SystemExit('MySQL initialization failed; no secrets printed. Check service and root access.')
    return result.stdout.strip()

local = ROOT / '.local'
if (local / CONFIG_NAME).exists():
    raise SystemExit('Local configuration exists; refusing to overwrite credentials.')
if query(f"SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='{DATABASE}';") != '0':
    raise SystemExit('Project database already exists; refusing to modify it.')
if query(f"SELECT COUNT(*) FROM mysql.user WHERE user IN ('{APP_USER}','{MIGRATION_USER}');") != '0':
    raise SystemExit('Project account names already exist; refusing to modify them.')

app_password, migration_password, admin_password = [secrets.token_urlsafe(24) for _ in range(3)]
query(f"""
CREATE DATABASE {DATABASE} CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER '{APP_USER}'@'localhost' IDENTIFIED BY '{app_password}';
CREATE USER '{MIGRATION_USER}'@'localhost' IDENTIFIED BY '{migration_password}';
GRANT SELECT, INSERT, UPDATE, DELETE ON {DATABASE}.* TO '{APP_USER}'@'localhost';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES ON {DATABASE}.* TO '{MIGRATION_USER}'@'localhost';
""")
local.mkdir(exist_ok=True)
(local / CONFIG_NAME).write_text(
    f'spring.datasource.url=jdbc:mysql://127.0.0.1:3306/{DATABASE}?characterEncoding=UTF-8&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true\n'
    f'spring.datasource.username={APP_USER}\n'
    f'spring.datasource.password={app_password}\n'
    f'spring.flyway.user={MIGRATION_USER}\n'
    f'spring.flyway.password={migration_password}\n'
    'knowledge.bootstrap.username=admin\n'
    f'knowledge.bootstrap.password={"" if TEST else admin_password}\n', encoding='utf-8')
if not TEST:
    (local / '首次登录.md').write_text(
    '# 本机开发访问\n\n网址：http://127.0.0.1:5173\n\n'
    f'初始化管理员：admin\n\n初始密码：{admin_password}\n\n'
    '此文件包含本机开发秘密，不要提交、转发或截图。管理员不自动拥有他人知识库内容权限。\n', encoding='utf-8')
print(f'Created isolated database {DATABASE}; separate DML and migration accounts. Credentials saved only under .local/.')
