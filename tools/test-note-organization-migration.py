"""V19 -> V20 upgrade with existing content and personal-workspace samples; test schema only."""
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
    assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['20']]
    assert all(sql(config, 'SELECT COUNT(*) FROM ' + table + ';') == [['0']] for table in ['personal_note_origin','personal_note_tag','personal_note_folder','personal_note_group']), 'New note tables must be empty before replay'
    suffix = uuid.uuid4().hex[:16]
    sql(config, "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES ('migration_" + suffix + "','unused','迁移样本','USER'); SET @u=LAST_INSERT_ID(); INSERT INTO knowledge_library(name,description,owner_id) VALUES ('问答迁移库','fixture',@u); SET @l=LAST_INSERT_ID(); INSERT INTO library_member(library_id,user_id,member_role) VALUES (@l,@u,'OWNER'); INSERT INTO knowledge_document(library_id,author_id,title,filename,content,original_data,sha256,byte_size) VALUES (@l,@u,'existing conversation document','fixture.txt','migration',X'6D6967726174696F6E',SHA2('migration',256),9); SET @d=LAST_INSERT_ID(); INSERT INTO personal_note(owner_id,title,content) VALUES (@u,'迁移前笔记','existing note'); SET @n=LAST_INSERT_ID(); INSERT INTO note_revision(note_id,version,title,content) VALUES (@n,0,'迁移前笔记','existing note'); INSERT INTO knowledge_conversation(owner_id,library_id,title) VALUES (@u,@l,'existing conversation'); SET @c=LAST_INSERT_ID(); INSERT INTO conversation_turn(conversation_id,request_key,question,answer,engine,strategy,evidence_json) VALUES (@c,UUID(),'migration question','mock answer','mock-v1','authorized-keyword-v1','[]'); INSERT INTO personal_search_history(user_id,query_text,search_mode,library_id,query_digest) VALUES (@u,'migration','exact',@l,SHA2('migration',256)); INSERT INTO personal_document_favorite(user_id,document_id) VALUES (@u,@d);")
    queries = [
        'SELECT id,title,version,sha256,byte_size,status,parse_state,SHA2(content,256),SHA2(original_data,256) FROM knowledge_document ORDER BY id;',
        'SELECT id,owner_id,title,content,version FROM personal_note ORDER BY id;',
        'SELECT * FROM personal_search_history ORDER BY id;',
        'SELECT * FROM personal_document_favorite ORDER BY user_id,document_id;', 'SELECT * FROM note_revision ORDER BY note_id,version;', 'SELECT * FROM knowledge_conversation ORDER BY id;', 'SELECT * FROM conversation_turn ORDER BY id;']
    before = [sql(config, q) for q in queries]
    assert all(before), 'All pre-existing feature samples required'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = [sql(dev, q) for q in queries]
    sql(config, "DROP TABLE personal_note_origin; DROP TABLE personal_note_tag; DROP TABLE personal_note_folder; DROP TABLE personal_note_group; ALTER TABLE personal_note DROP INDEX uq_note_owner; ALTER TABLE personal_note DROP COLUMN organization_version; DELETE FROM flyway_schema_history WHERE version='20';", migration=True)
    process = None
    try:
        with (ROOT / '.local/migration-note-organization.log').open('wb') as log:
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
            assert all(sql(config, 'SELECT COUNT(*) FROM ' + table + ';') == [['0']] for table in ['personal_note_origin','personal_note_tag','personal_note_folder','personal_note_group'])
            assert sql(config, "SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema=DATABASE() AND table_name IN ('personal_note_origin','personal_note_tag','personal_note_folder','personal_note_group');") == [['6']]
            assert sql(config, 'SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;') == [['20']]
            assert sql(config, 'SELECT COUNT(*) FROM personal_note WHERE organization_version<>0;') == [['0']]
            assert [sql(dev, q) for q in queries] == dev_before
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    names = ['existing documents notes revisions conversations and turns preserved', 'new organization and origin tables empty', 'six ownership and cascade foreign keys present', 'old notes receive zero organization version and Flyway reaches V20', 'development data unchanged']
    (ROOT / 'docs/evidence/migration-note-organization.json').write_text(json.dumps({'date': '2026-11-15', 'from': 19, 'to': 20, 'schema': 'zhixu_security_test', 'passed': len(names), 'failed': 0, 'checks': names}, ensure_ascii=False, indent=2), encoding='utf-8')
    print('V19 to V20 migration: 5 checks passed; development data unchanged.')


if __name__ == '__main__':
    main()
