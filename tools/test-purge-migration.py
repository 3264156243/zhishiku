"""Read-only before/after preservation evidence around the application's V61 migration."""
import argparse,datetime,hashlib,json
from project_data import ROOT,load_config,sql

parser=argparse.ArgumentParser();parser.add_argument('--stage',choices=['before','after'],required=True);args=parser.parse_args()
config=load_config(ROOT/'.local/application.properties');assert config['_schema']=='zhixu_dev'
queries={
 'accounts':"SELECT id,username,enabled,auth_version,must_change_password FROM app_user ORDER BY id;",
 'libraries':"SELECT id,version,used_bytes,reserved_bytes,state FROM knowledge_library ORDER BY id;",
 'documents':"SELECT id,version,sha256,content_revision,deleted_at,byte_size FROM knowledge_document ORDER BY id;",
 'tasks':"SELECT id,state,version FROM document_task ORDER BY id;",
}
state={name:hashlib.sha256(json.dumps(sql(config,q),ensure_ascii=False).encode('utf-8')).hexdigest() for name,q in queries.items()}
version=sql(config,'SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1;')[0][0]
private=ROOT/'.local/purge-migration-before.json'
if args.stage=='before':
 assert version=='60';private.write_text(json.dumps(state),encoding='utf-8');print('V60 development preservation baseline recorded.')
else:
 assert version=='61' and state==json.loads(private.read_text(encoding='utf-8'))
 assert sql(config,'SELECT COUNT(*) FROM document_purge;')==[['0']]
 result={'recordedAt':datetime.datetime.now().astimezone().isoformat(),'from':'60','to':'61','checksPassed':5,'preserved':list(queries),'developmentPurgeRecords':0}
 (ROOT/'docs/evidence/document-purge-migration.json').write_text(json.dumps(result,indent=2),encoding='utf-8');print('V60 to V61 migration and four data fingerprints preserved.')
