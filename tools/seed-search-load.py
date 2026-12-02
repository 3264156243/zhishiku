"""Create synthetic search-only fixtures in the disposable schema; no product acceptance claim."""
import argparse
import collections
import hashlib
import json
from pathlib import Path
from project_data import ROOT, load_config, sql

parser = argparse.ArgumentParser()
parser.add_argument('--documents', type=int, default=2000)
args = parser.parse_args()
if not 100 <= args.documents <= 20000 or args.documents % 20:
    raise SystemExit('Synthetic document count must be a multiple of 20 between 100 and 20000.')
config = load_config(ROOT / '.local/e2e.properties')
if config['_schema'] != 'zhixu_security_test':
    raise SystemExit('Only the disposable zhixu_security_test database is allowed.')
assert sql(config, "SELECT COUNT(*) FROM app_user WHERE username='admin' AND enabled=TRUE;") == [['1']], 'Initialize isolated application first'
assert sql(config, "SELECT COUNT(*) FROM app_user WHERE username LIKE 'qa_load_%';") == [['0']], 'Reset disposable fixtures before reseeding'
sql(config, """
START TRANSACTION;
INSERT INTO app_user(username,password_hash,display_name,system_role)
SELECT 'qa_load_reader',password_hash,'Synthetic load reader','USER' FROM app_user WHERE username='admin';
INSERT INTO app_user(username,password_hash,display_name,system_role)
SELECT 'qa_load_author',password_hash,'Synthetic load author','USER' FROM app_user WHERE username='admin';
INSERT INTO app_user(username,password_hash,display_name,system_role)
SELECT 'qa_load_outsider',password_hash,'Synthetic load outsider','USER' FROM app_user WHERE username='admin';
INSERT INTO knowledge_library(name,description,owner_id)
SELECT name,'Synthetic search load data; bypasses business publication workflow',u.id FROM app_user u
JOIN (SELECT 'Synthetic search A' AS name UNION ALL SELECT 'Synthetic search B' UNION ALL SELECT 'Synthetic foreign') names WHERE u.username='admin';
INSERT INTO library_member(library_id,user_id,member_role,can_download)
SELECT l.id,u.id,'OWNER',TRUE FROM knowledge_library l JOIN app_user u ON u.id=l.owner_id WHERE l.name IN ('Synthetic search A','Synthetic search B','Synthetic foreign');
INSERT INTO library_member(library_id,user_id,member_role,can_download)
SELECT l.id,u.id,'READER',FALSE FROM knowledge_library l JOIN app_user u ON u.username='qa_load_reader' WHERE l.name IN ('Synthetic search A','Synthetic search B');
COMMIT;
""")
libraries = {name: int(identity) for identity, name in sql(config, "SELECT id,name FROM knowledge_library WHERE name IN ('Synthetic search A','Synthetic search B','Synthetic foreign');")}
author = int(sql(config, "SELECT id FROM app_user WHERE username='qa_load_author';")[0][0])
items = []
counts = collections.defaultdict(lambda: collections.Counter())


def literal(value):
    return "CONVERT(0x" + value.encode('utf-8').hex() + " USING utf8mb4)"


for start in range(0, args.documents, 100):
    values = []
    for index in range(start, min(args.documents, start + 100)):
        kind = index % 10
        scope = 'Synthetic foreign' if kind == 4 else 'Synthetic search A' if index % 20 < 10 else 'Synthetic search B'
        keyword = '差旅报销' if index % 3 else '研发流程'
        text = f'{keyword} synthetic fixture {index:06d}. ' + ('审批制度与文档检索性能样本。' * 8)
        raw = text.encode('utf-8')
        status = 'DRAFT' if kind == 2 else 'PUBLISHED'
        values.append(f"({libraries[scope]},{author},{literal(keyword + ' load ' + str(index))},{literal('load-' + str(index) + '.txt')},{literal(text)},0x{raw.hex()},'{hashlib.sha256(raw).hexdigest()}',{len(raw)},'{status}',2,{1 if kind == 3 else 0},'READY')")
        items.append({'index': index, 'kind': kind, 'scope': scope, 'keyword': keyword})
        if kind in [5, 6, 7, 9]:
            counts[scope][keyword] += 1
        if kind in [0, 1, 5, 6, 7, 8, 9]:
            counts[scope][keyword + ':includeInactive'] += 1
    sql(config, 'INSERT INTO knowledge_document(library_id,author_id,title,filename,content,original_data,sha256,byte_size,status,version,restricted,parse_state) VALUES ' + ','.join(values) + ';')
sql(config, """
START TRANSACTION;
INSERT INTO document_metadata(document_id,effective_from,expires_at)
SELECT id,CASE WHEN MOD(CAST(SUBSTRING_INDEX(SUBSTRING_INDEX(filename,'.',1),'-',-1) AS UNSIGNED),10)=1 THEN '2099-01-01' ELSE NULL END,
CASE WHEN MOD(CAST(SUBSTRING_INDEX(SUBSTRING_INDEX(filename,'.',1),'-',-1) AS UNSIGNED),10)=0 THEN '2001-01-01' ELSE NULL END
FROM knowledge_document WHERE author_id=(SELECT id FROM app_user WHERE username='qa_load_author');
INSERT INTO document_search_chunk(document_id,chunk_number,search_text)
SELECT id,0,title FROM knowledge_document WHERE author_id=(SELECT id FROM app_user WHERE username='qa_load_author') AND status='PUBLISHED';
INSERT INTO document_search_chunk(document_id,chunk_number,search_text)
SELECT id,1,content FROM knowledge_document WHERE author_id=(SELECT id FROM app_user WHERE username='qa_load_author') AND status='PUBLISHED';
COMMIT;
""")
identities = {int(filename.removeprefix('load-').removesuffix('.txt')): int(identity) for identity, filename in sql(config, f'SELECT id,filename FROM knowledge_document WHERE author_id={author};')}
replacements = []
for item in items:
    if item['kind'] == 8 and item['index'] + 1 in identities:
        replacements.append(f"UPDATE document_metadata SET replacement_document_id={identities[item['index'] + 1]} WHERE document_id={identities[item['index']]};")
sql(config, 'START TRANSACTION;' + ''.join(replacements) + 'COMMIT;')
foreign_ids = [identities[item['index']] for item in items if item['kind'] in [0, 1, 2, 3, 4, 8]]
manifest = {'schema': 'zhixu_security_test', 'documents': args.documents, 'libraries': libraries,
            'expected': {key: dict(value) for key, value in counts.items()}, 'hiddenIds': foreign_ids,
            'indexChunks': int(sql(config, f'SELECT COUNT(*) FROM document_search_chunk c JOIN knowledge_document d ON d.id=c.document_id WHERE d.author_id={author};')[0][0]),
            'fixtureMethod': 'direct synthetic SQL, not business import/publication acceptance',
            'shape': 'two authorized libraries; foreign, draft, ACL, expired, future and one-hop replacement cases'}
(ROOT / '.local/search-load-fixture.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding='utf-8')
print(f'Seeded {args.documents} synthetic documents only in the disposable database; manifest is private.')
