"""Seed ONLY a synthetic browser fixture's checkpoint for progress rendering; never run a model."""
import argparse, math, struct, uuid
from project_data import ROOT, load_config, sql

parser=argparse.ArgumentParser()
parser.add_argument('--document',type=int,required=True)
parser.add_argument('--run',required=True)
args=parser.parse_args()
assert args.document>0 and str(uuid.UUID(args.run))==args.run
config=load_config(ROOT/'.local/e2e.properties')
assert config['_schema']=='zhixu_security_test'
expected='差旅制度'+'企😀业'*4200
rows=sql(config,f"SELECT d.content,j.run_id,j.state FROM knowledge_document d JOIN embedding_job j ON j.document_id=d.id WHERE d.id={args.document} AND d.filename='长文分批展示.txt';")
assert rows==[[expected,args.run,'QUEUED']], 'Refusing to modify non-fixture or stale job'
total=math.ceil(len(expected)/240)
vector=struct.pack('>1024f',1,*([0]*1023)).hex()
commands=['START TRANSACTION;',f"UPDATE embedding_job SET state='RETRY_WAIT',version=version+1,attempts=1,total_chunks={total},completed_chunks=32,error_code='MODEL_UNAVAILABLE',next_attempt_at='2030-01-01 00:00:00',updated_at=CURRENT_TIMESTAMP(6) WHERE document_id={args.document} AND run_id='{args.run}' AND state='QUEUED';"]
commands.extend(f"INSERT INTO embedding_job_stage(document_id,run_id,chunk_number,embedding) VALUES ({args.document},'{args.run}',{i},X'{vector}');" for i in range(32))
commands.append('COMMIT;')
sql(config,'\n'.join(commands))
assert sql(config,f'SELECT completed_chunks,total_chunks,(SELECT COUNT(*) FROM embedding_job_stage WHERE document_id={args.document}) FROM embedding_job WHERE document_id={args.document};')==[['32',str(total),'32']]
print('Synthetic browser checkpoint seeded: 32/'+str(total)+'; rendering check only.')
