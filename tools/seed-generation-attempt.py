"""Create/expire ONLY the synthetic abandoned attempt used by browser UI verification."""
import sys
import re
from pathlib import Path
from project_data import load_config,sql

cfg=load_config(Path(__file__).resolve().parents[1]/'.local/e2e.properties')
assert cfg['_schema']=='zhixu_security_test'
mode,conversation,owner,nonce=sys.argv[1:]
assert mode in {'seed','expire'} and conversation.isdecimal() and owner.isdecimal()
assert re.fullmatch(r'[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}',nonce)
assert sql(cfg,f"SELECT COUNT(*) FROM knowledge_conversation c JOIN app_user u ON u.id=c.owner_id WHERE c.id={conversation} AND u.id={owner} AND u.username='qa_web_generation_editor' AND c.title='网页生成身份回归'")==[['1']]
if mode=='seed':
 assert sql(cfg,f"SELECT COUNT(*) FROM conversation_generation WHERE conversation_id={conversation} AND state IN ('PREPARING','GENERATING','CANCEL_REQUESTED')")==[['0']]
 sql(cfg,f"SET time_zone='+00:00'; INSERT INTO conversation_generation(conversation_id,owner_id,request_key,payload_hash,state,started_at,deadline_at) VALUES ({conversation},{owner},'{nonce}',REPEAT('0',64),'GENERATING',UTC_TIMESTAMP(6),DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 60 SECOND));")
else:
 sql(cfg,f"SET time_zone='+00:00'; UPDATE conversation_generation SET deadline_at=DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 SECOND) WHERE conversation_id={conversation} AND owner_id={owner} AND request_key='{nonce}';")
print('Synthetic isolated generation fixture '+mode+' verified.')
