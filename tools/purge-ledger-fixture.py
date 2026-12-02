"""Capture a PRE-DESTRUCTION snapshot and later append authorized destruction receipts."""
import argparse
import json
from project_data import ROOT, backup, load_config, sql, tables
from purge_ledger import initialize, export

parser = argparse.ArgumentParser()
parser.add_argument('--stage', choices=['before', 'after'], required=True)
args = parser.parse_args()
config = load_config(ROOT / '.local/e2e.properties')
assert config['_schema'] == 'zhixu_security_test'
path = ROOT / '.local/purge-ledger-fixture.json'
fixture = json.loads(path.read_text(encoding='utf-8'))
vault = ROOT / '.local/independent-ledgers' / fixture['run']
if args.stage == 'before':
    if 'embedding_index_publication' in tables(config):
        for doc in [int(fixture['document']), int(fixture['external'])]:
            sql(config, f"INSERT INTO embedding_index_publication(document_id,build_id,document_version,content_revision,model,dimensions,chunk_count,chunk_algorithm,chunk_max_code_points,chunk_min_boundary_code_points) VALUES ({doc},UUID(),0,1,'synthetic-ledger-fixture',1024,1,'synthetic-fixture',240,100);")
        fixture['publicationRecords'] = 2
    if 'embedding_index_snapshot' in tables(config):
        for doc in [int(fixture['document']), int(fixture['external'])]:
            sql(config, f"SET @snap=UUID(); INSERT INTO embedding_index_snapshot(id,document_id,source_build_id,document_version,content_revision,model,dimensions,chunk_count,chunk_algorithm,chunk_max_code_points,chunk_min_boundary_code_points,integrity_sha256) VALUES (@snap,{doc},UUID(),0,1,'synthetic-ledger-fixture',1024,1,'synthetic-fixture',240,100,REPEAT('0',64)); INSERT INTO embedding_snapshot_chunk(document_id,snapshot_id,chunk_number,segment_index,start_offset,end_offset,embedding) VALUES ({doc},@snap,0,-1,0,1,UNHEX(REPEAT('00',4096)));")
        fixture['indexSnapshots'] = 2
    if 'embedding_target_generation' in tables(config):
        for doc in [int(fixture['document']), int(fixture['external'])]:
            sql(config, f"INSERT IGNORE INTO embedding_migration_target(library_id,version_no,model,dimensions,created_by) SELECT library_id,1,'synthetic-ledger-fixture',4096,'fixture' FROM knowledge_document WHERE id={doc}; SET @gen=UUID(); INSERT INTO embedding_target_generation(id,document_id,library_id,target_version,content_revision,document_version,provider,model,dimensions,profile_sha256,plan_sha256,total_chunks,created_by) SELECT @gen,id,library_id,1,content_revision,version,'fixture','synthetic-ledger-fixture',4096,REPEAT('0',64),REPEAT('0',64),1,'fixture' FROM knowledge_document WHERE id={doc}; INSERT INTO embedding_target_chunk(generation_id,document_id,chunk_number,segment_index,start_offset,end_offset,embedding) VALUES (@gen,{doc},0,-1,0,1,UNHEX(REPEAT('00',16384)));")
        fixture['targetGenerations'] = 2
    if 'embedding_target_job' in tables(config):
        sql(config,"INSERT INTO embedding_target_job(generation_id,document_id,library_id,actor,actor_auth_version,state) SELECT id,document_id,library_id,'fixture',0,'QUEUED' FROM embedding_target_generation;")
        fixture['targetJobs'] = 2
    initialized = initialize(config, vault)
    assert initialized['records'] == 0
    snapshot = ROOT / '.local/backups' / fixture['run']
    manifest = backup(config, snapshot)
    assert manifest['purgeLedgerRequired'] and len(manifest['objects']) >= 2
    fixture.update(vault=str(vault), snapshot=str(snapshot))
else:
    if fixture.get('targetJobs'):
        assert sql(config,'SELECT COUNT(*) FROM embedding_target_job;') == [['0']]
    if fixture.get('targetGenerations'):
        ids = ','.join(str(int(fixture[k])) for k in ['document', 'external'])
        for table in ['embedding_target_chunk', 'embedding_target_generation']:
            assert sql(config, f'SELECT COUNT(*) FROM {table} WHERE document_id IN ({ids});') == [['0']]
    if fixture.get('publicationRecords'):
        ids = ','.join(str(int(fixture[k])) for k in ['document', 'external'])
        assert sql(config, f'SELECT COUNT(*) FROM embedding_index_publication WHERE document_id IN ({ids});') == [['0']]
    if fixture.get('indexSnapshots'):
        for table in ['embedding_snapshot_chunk','embedding_index_snapshot']:
            assert sql(config, f'SELECT COUNT(*) FROM {table} WHERE document_id IN ({ids});') == [['0']]
    result = export(config, vault)
    assert result['records'] == 3
    fixture['ledgerSha256'] = result['sha256']
path.write_text(json.dumps(fixture), encoding='utf-8')
print('Pre-destruction snapshot captured.' if args.stage == 'before' else 'Latest signed destruction ledger retained independently.')
