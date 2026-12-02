"""Read-only preservation check for V63 -> V64. Never mutates developer accounts or content."""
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
private=ROOT/'.local/scoped-audit-migration-before.json'
if args.stage=='before':
 assert version=='63';private.write_text(json.dumps(state),encoding='utf-8');print('V63 development fingerprints recorded.')
else:
 assert version=='64' and state==json.loads(private.read_text(encoding='utf-8'))
 assert sql(config,'SELECT COUNT(*) FROM account_audit_scope;')==[['0']]
 assert sql(config,'SELECT COUNT(*) FROM app_user WHERE audit_version<>0;')==[['0']]
 output={'recordedAt':datetime.datetime.now().astimezone().isoformat(),'from':'63','to':'64','checksPassed':7,'preserved':list(queries),'automaticAuditGrants':0,'changedAuditVersions':0}
 (ROOT/'docs/evidence/scoped-audit-migration.json').write_text(json.dumps(output,indent=2),encoding='utf-8');print('V63 to V64 preservation checks passed; no implicit audit grants.')
