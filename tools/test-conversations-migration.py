"""V18 -> V19 upgrade with existing content and personal-workspace samples; test schema only."""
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
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['19']]
    assert sql(config, 'SELECT COUNT(*) FROM knowledge_conversation;') == [['0']], 'Run before conversation fixtures'
    suffix = uuid.uuid4().hex[:16]
    sql(config, "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES ('migration_" + suffix + "','unused','迁移样本','USER'); SET @u=LAST_INSERT_ID(); INSERT INTO knowledge_library(name,description,owner_id) VALUES ('问答迁移库','fixture',@u); SET @l=LAST_INSERT_ID(); INSERT INTO library_member(library_id,user_id,member_role) VALUES (@l,@u,'OWNER'); INSERT INTO knowledge_document(library_id,author_id,title,filename,content,original_data,sha256,byte_size) VALUES (@l,@u,'existing conversation document','fixture.txt','migration',X'6D6967726174696F6E',SHA2('migration',256),9); SET @d=LAST_INSERT_ID(); INSERT INTO personal_note(owner_id,title,content) VALUES (@u,'迁移前笔记','existing note'); INSERT INTO personal_search_history(user_id,query_text,search_mode,library_id,query_digest) VALUES (@u,'migration','exact',@l,SHA2('migration',256)); INSERT INTO personal_document_favorite(user_id,document_id) VALUES (@u,@d);")
    queries = [
        'SELECT id,title,version,sha256,byte_size,status,parse_state,SHA2(content,256),SHA2(original_data,256) FROM knowledge_document ORDER BY id;',
        'SELECT id,owner_id,title,content,version FROM personal_note ORDER BY id;',
        'SELECT * FROM personal_search_history ORDER BY id;',
        'SELECT * FROM personal_document_favorite ORDER BY user_id,document_id;']
    before = [sql(config, q) for q in queries]
    assert all(before), 'All pre-existing feature samples required'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = [sql(dev, q) for q in queries]
    sql(config, "DROP TABLE conversation_turn; DROP TABLE knowledge_conversation; DELETE FROM flyway_schema_history WHERE version='19';", migration=True)
    process = None
    try:
        with (ROOT / '.local/migration-conversations.log').open('wb') as log:
            process = subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar', str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'), '--server.port=8081', '--spring.config.import=file:../.local/e2e.properties', '--knowledge.tasks.enabled=false'], cwd=ROOT / 'backend', stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            for _ in range(90):
                assert process.poll() is None, 'Inspect private migration log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            break
                except Exception:
                    time.sleep(.5)
            else:
                raise RuntimeError('Migration startup timeout')
            assert [sql(config, q) for q in queries] == before
            assert all(sql(config, 'SELECT COUNT(*) FROM ' + table + ';') == [['0']] for table in ['knowledge_conversation', 'conversation_turn'])
            assert sql(config, "SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema=DATABASE() AND table_name IN ('knowledge_conversation','conversation_turn');") == [['3']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['19']]
            assert [sql(dev, q) for q in queries] == dev_before
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    names = ['existing documents notes search history and favorites preserved', 'new conversation tables empty', 'three ownership and cascade foreign keys present', 'Flyway reaches V19', 'development data unchanged']
    (ROOT / 'docs/evidence/migration-conversations.json').write_text(json.dumps({'date': '2026-11-14', 'from': 18, 'to': 19, 'schema': 'zhixu_security_test', 'passed': len(names), 'failed': 0, 'checks': names}, ensure_ascii=False, indent=2), encoding='utf-8')
    print('V18 to V19 migration: 5 checks passed; development data unchanged.')


if __name__ == '__main__':
    main()
