"""Read-only preservation check for V64 -> V65. Never mutates developer accounts or content."""
import argparse, datetime, hashlib, json
from project_data import ROOT, load_config, sql

parser=argparse.ArgumentParser();parser.add_argument('--stage',choices=['before','after'],required=True);args=parser.parse_args()
config=load_config(ROOT/'.local/application.properties');assert config['_schema']=='zhixu_dev'
queries={
 'accounts':'SELECT id,username,enabled,auth_version,must_change_password FROM app_user ORDER BY id;',
 'libraries':'SELECT id,version,used_bytes,reserved_bytes,state FROM knowledge_library ORDER BY id;',
 'documents':'SELECT id,version,sha256,content_revision,deleted_at,byte_size FROM knowledge_document ORDER BY id;',
 'tasks':'SELECT id,state,version FROM document_task ORDER BY id;',
 'dataIdentity':'SELECT instance_id,ledger_enabled,applied_ledger_sha256 FROM data_recovery_state WHERE id=1;',
}
state={k:hashlib.sha256(json.dumps(sql(config,q),ensure_ascii=False).encode()).hexdigest() for k,q in queries.items()}
version=sql(config,'SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1;')[0][0]
private=ROOT/'.local/embedding-jobs-migration-before.json'
if args.stage=='before':
 assert version=='64';private.write_text(json.dumps(state),encoding='utf-8');print('V64 development fingerprints recorded.')
else:
 assert version=='65' and state==json.loads(private.read_text(encoding='utf-8'))
 assert sql(config,'SELECT COUNT(*) FROM embedding_job;')==[['0']]
 assert sql(config,'SELECT COUNT(*) FROM embedding_update_policy;')==[['0']]
 output={'recordedAt':datetime.datetime.now().astimezone().isoformat(),'from':'64','to':'65','checksPassed':7,'preserved':list(queries),'automaticUpdatePolicies':0,'queuedJobs':0}
 (ROOT/'docs/evidence/embedding-jobs-migration.json').write_text(json.dumps(output,indent=2),encoding='utf-8');print('V64 to V65 preservation checks passed; no implicit automatic external calls.')
