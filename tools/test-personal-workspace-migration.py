"""V17 to V18 replay in disposable MySQL only; never removes personal production data."""
import json
import socket
import subprocess
import time
import urllib.request
import uuid
from project_data import ROOT, load_config, sql


def main():
    config = load_config(ROOT / '.local/e2e.properties')
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['18']]
    for table in ['personal_search_history', 'personal_document_favorite']:
        assert sql(config, 'SELECT COUNT(*) FROM ' + table + ';') == [['0']], 'Personal fixtures must be empty before replay'
    suffix = uuid.uuid4().hex[:16]
    sql(config, "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES ('migration_" + suffix + "','unused','迁移样本','USER'); SET @migrationUser=LAST_INSERT_ID(); INSERT INTO knowledge_library(name,description,owner_id) VALUES ('迁移资料库','fixture',@migrationUser); SET @migrationLibrary=LAST_INSERT_ID(); INSERT INTO library_member(library_id,user_id,member_role) VALUES (@migrationLibrary,@migrationUser,'OWNER'); INSERT INTO knowledge_document(library_id,author_id,title,filename,content,original_data,sha256,byte_size) VALUES (@migrationLibrary,@migrationUser,'existing migration doc','fixture.txt','migration',X'6D6967726174696F6E',SHA2('migration',256),9); INSERT INTO personal_note(owner_id,title,content) VALUES (@migrationUser,'旧笔记','existing migration note');")
    queries = ['SELECT id,title,version,sha256,byte_size,status,parse_state,SHA2(content,256),SHA2(original_data,256) FROM knowledge_document ORDER BY id;', 'SELECT id,owner_id,title,content,version FROM personal_note ORDER BY id;']
    before = [sql(config, q) for q in queries]
    assert all(before), 'Existing document and note fixtures required'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = [sql(dev, q) for q in queries]
    sql(config, "DROP TABLE personal_document_favorite; DROP TABLE personal_search_history; DELETE FROM flyway_schema_history WHERE version='18';", migration=True)
    process = None
    try:
        with (ROOT / '.local/migration-personal-workspace.log').open('wb') as log:
            process = subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar', str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'),
                '--server.port=8081', '--spring.config.import=file:../.local/e2e.properties', '--knowledge.tasks.enabled=false'],
                cwd=ROOT / 'backend', stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            for _ in range(90):
                assert process.poll() is None, 'Migration process failed; inspect private log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as r:
                        if r.status == 200: break
                except Exception: time.sleep(.5)
            else: raise RuntimeError('Migration readiness timed out')
            assert [sql(config, q) for q in queries] == before
            assert all(sql(config, 'SELECT COUNT(*) FROM ' + t + ';') == [['0']] for t in ['personal_search_history', 'personal_document_favorite'])
            assert sql(config, "SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema=DATABASE() AND table_name IN ('personal_search_history','personal_document_favorite');") == [['3']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['18']]
            assert [sql(dev, q) for q in queries] == dev_before
    finally:
        if process is not None and process.poll() is None:
            process.terminate(); process.wait(timeout=30)
    names = ['existing documents and notes unchanged', 'new personal tables initially empty', 'three scoped foreign keys present', 'Flyway reaches V18', 'development data unchanged']
    (ROOT / 'docs/evidence/migration-personal-workspace.json').write_text(json.dumps({'date': '2026-11-14', 'from': 17, 'to': 18, 'schema': 'zhixu_security_test',
        'passed': len(names), 'failed': 0, 'checks': [{'name': n, 'result': 'passed'} for n in names]}, ensure_ascii=False, indent=2), encoding='utf-8')
    print('V17 to V18 migration: 5 checks passed; development data unchanged.')


if __name__ == '__main__': main()
