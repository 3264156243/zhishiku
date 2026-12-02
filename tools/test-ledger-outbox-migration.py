"""Read-only V62 -> V63 developer data preservation evidence."""
import argparse,datetime,hashlib,json
from project_data import ROOT,load_config,sql

parser=argparse.ArgumentParser();parser.add_argument('--stage',choices=['before','after'],required=True);args=parser.parse_args()
config=load_config(ROOT/'.local/application.properties');assert config['_schema']=='zhixu_dev'
queries={
 'accounts':'SELECT id,username,enabled,auth_version,must_change_password FROM app_user ORDER BY id;',
 'libraries':'SELECT id,version,used_bytes,reserved_bytes,state FROM knowledge_library ORDER BY id;',
 'documents':'SELECT id,version,sha256,content_revision,deleted_at,byte_size FROM knowledge_document ORDER BY id;',
 'tasks':'SELECT id,state,version FROM document_task ORDER BY id;',
 'dataIdentity':'SELECT instance_id,ledger_enabled,applied_ledger_sha256 FROM data_recovery_state WHERE id=1;',
}
state={name:hashlib.sha256(json.dumps(sql(config,q),ensure_ascii=False).encode('utf-8')).hexdigest() for name,q in queries.items()}
version=sql(config,'SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1;')[0][0]
private=ROOT/'.local/ledger-outbox-migration-before.json'
if args.stage=='before':
 assert version=='62';private.write_text(json.dumps(state),encoding='utf-8');print('V62 development preservation baseline recorded.')
else:
 assert version=='63' and state==json.loads(private.read_text(encoding='utf-8'))
 assert sql(config,'SELECT COUNT(*) FROM document_purge;')==[['0']]
 assert sql(config,'SELECT COUNT(*) FROM purge_ledger_outbox;')==[['0']]
 output={'recordedAt':datetime.datetime.now().astimezone().isoformat(),'from':'62','to':'63','checksPassed':7,'preserved':list(queries),'developmentPurgeRecords':0,'developmentOutboxRecords':0}
 (ROOT/'docs/evidence/ledger-worker-migration.json').write_text(json.dumps(output,indent=2),encoding='utf-8');print('V62 to V63: five fingerprints and zero development destruction/outbox verified.')
