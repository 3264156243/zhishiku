"""Read-only V68 -> V69 preservation checks; never rewrites existing index metadata."""
import argparse
import datetime
import hashlib
import json
from project_data import ROOT, load_config, sql

parser = argparse.ArgumentParser()
parser.add_argument('--stage', choices=['before', 'after'], required=True)
args = parser.parse_args()
config = load_config(ROOT / '.local/application.properties')
assert config['_schema'] == 'zhixu_dev'
queries = {
    'accounts': 'SELECT id,username,enabled,auth_version,must_change_password FROM app_user ORDER BY id;',
    'libraries': 'SELECT id,version,used_bytes,reserved_bytes,state FROM knowledge_library ORDER BY id;',
    'documents': 'SELECT id,version,sha256,content_revision,deleted_at,byte_size FROM knowledge_document ORDER BY id;',
    'tasks': 'SELECT id,state,version FROM document_task ORDER BY id;',
    'embeddingJobs': 'SELECT document_id,run_id,state,version FROM embedding_job ORDER BY document_id;',
    'embeddingPolicy': 'SELECT library_id,actor_id,enabled,version FROM embedding_update_policy ORDER BY library_id;',
    'dataIdentity': 'SELECT instance_id,ledger_enabled,applied_ledger_sha256 FROM data_recovery_state WHERE id=1;',
    'publishedVectors': 'SELECT document_id,chunk_number,content_revision,build_id,SHA2(embedding,256) FROM document_embedding_chunk ORDER BY document_id,chunk_number;',
    'publicationRecords': 'SELECT * FROM embedding_index_publication ORDER BY id;',
    'snapshots': 'SELECT * FROM embedding_index_snapshot ORDER BY id;',
    'snapshotVectors': 'SELECT snapshot_id,chunk_number,SHA2(embedding,256) FROM embedding_snapshot_chunk ORDER BY snapshot_id,chunk_number;',
    'stagedVectors': 'SELECT document_id,run_id,chunk_number,SHA2(embedding,256) FROM embedding_job_stage ORDER BY document_id,chunk_number;',
}
state = {k: hashlib.sha256(json.dumps(sql(config, q), ensure_ascii=False).encode()).hexdigest() for k, q in queries.items()}
version = sql(config, 'SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1;')[0][0]
private = ROOT / '.local/embedding-migration-target-schema-before.json'
if args.stage == 'before':
    assert version == '68'
    private.write_text(json.dumps(state), encoding='utf-8')
    print('V68 development fingerprints recorded (12 groups, including published/staged vectors).')
else:
    assert version == '69' and state == json.loads(private.read_text(encoding='utf-8'))
    assert sql(config, 'SELECT COUNT(*) FROM embedding_migration_target;') == [['0']]
    output = {'recordedAt': datetime.datetime.now().astimezone().isoformat(), 'from': '68', 'to': '69',
              'preserved': list(queries), 'preservedGroups': 12, 'existingIndexesNotBackfilled': True,
              'automaticRebuildTriggered': False}
    (ROOT / 'docs/evidence/embedding-migration-target-schema.json').write_text(json.dumps(output, indent=2), encoding='utf-8')
    print('V68 -> V69 verified: all 12 fingerprint groups preserved; no inferred historical policy or automatic rebuild.')
