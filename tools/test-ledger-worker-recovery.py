"""Committed head/uncommitted acknowledgement and a new-process retry in the isolated schema."""
import datetime
import importlib.util
import json
import subprocess
from pathlib import Path
from unittest.mock import patch
from project_data import ROOT, load_config, sql
import purge_ledger as ledger

config = load_config(ROOT/'.local/e2e.properties')
assert config['_schema'] == 'zhixu_security_test'
f = json.loads((ROOT/'.local/ledger-worker-fixture.json').read_text(encoding='utf-8'))
document = int(f['document'])
assert document > 0
original = sql(config, f'SELECT request_hash FROM document_purge WHERE document_id={document};')
assert len(original) == 1
quota = sql(config, f'SELECT used_bytes FROM knowledge_library WHERE id={int(f["library"])};')
sql(config, f"UPDATE purge_ledger_outbox SET state='PENDING',synced_at=NULL,ledger_sha256=NULL,attempts=0,last_code=NULL,next_attempt_at=CURRENT_TIMESTAMP(6) WHERE document_id={document};")
before = ledger.load_latest(f['vault'])[1]
spec = importlib.util.spec_from_file_location('ledger_worker', ROOT/'tools/purge-ledger-worker.py')
worker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(worker)
real_sql = ledger.sql

def fail_ack(config, statement):
    if 'UPDATE purge_ledger_outbox o JOIN' in statement:
        raise RuntimeError('simulated database acknowledgement interruption')
    return real_sql(config, statement)

with patch.object(ledger, 'sql', side_effect=fail_ack):
    assert worker.cycle(config, f['vault']) is False
assert ledger.load_latest(f['vault'])[1] != before
assert sql(config, f'SELECT state,attempts,last_code FROM purge_ledger_outbox WHERE document_id={document};') == [['PENDING','1','LEDGER_UNAVAILABLE']]
sql(config, f'UPDATE purge_ledger_outbox SET next_attempt_at=CURRENT_TIMESTAMP(6) WHERE document_id={document};')
result = subprocess.run(['py','-3.13',str(ROOT/'tools/purge-ledger-worker.py'),'--config',str(ROOT/'.local/e2e.properties'),'--vault',f['vault'],'--once'],cwd=ROOT,capture_output=True,timeout=60)
(ROOT/'.local/worker-recovery-process.log').write_bytes(result.stdout+result.stderr)
assert result.returncode == 0
assert sql(config, f'SELECT state,last_code FROM purge_ledger_outbox WHERE document_id={document};') == [['SYNCED','NULL']]
head = ledger.load_latest(f['vault'])[1]
assert sql(config, f'SELECT ledger_sha256 FROM purge_ledger_outbox WHERE document_id={document};') == [[head]]
assert sql(config, f'SELECT request_hash FROM document_purge WHERE document_id={document};') == original
assert sql(config, f'SELECT used_bytes FROM knowledge_library WHERE id={int(f["library"])};') == quota
assert sql(config, f"SELECT COUNT(*) FROM audit_event WHERE action='DOCUMENT_PERMANENTLY_ERASED' AND resource_id='{document}';") == [['1']]
# Idle cycles retain heartbeat but do not grow the full ledger indefinitely.
assert worker.cycle(config, f['vault'])
assert ledger.load_latest(f['vault'])[1] == head
vault=Path(f['vault']).resolve()
assert vault.is_relative_to((ROOT/'.local/independent-ledgers').resolve()) and vault.name.startswith('worker_')
key=vault/'key.bin';parked=vault/'key.recovery-test'
key.rename(parked)
try:
    assert worker.cycle(config,vault) is False
    assert sql(config,'SELECT last_code FROM purge_ledger_worker_state WHERE id=1;') == [['LEDGER_UNVERIFIED']]
    metrics=subprocess.run(['py','-3.13',str(ROOT/'tools/purge-ledger-worker.py'),'--config',str(ROOT/'.local/e2e.properties'),'--status'],cwd=ROOT,capture_output=True,timeout=30)
    assert metrics.returncode==0
    status=json.loads(metrics.stdout)
    assert status['pending']==0 and status['workerHealthy'] is False
finally:
    parked.rename(key)
assert worker.cycle(config,vault)
assert ledger.load_latest(vault)[1]==head
assert sql(config,'SELECT last_code FROM purge_ledger_worker_state WHERE id=1;') == [['NULL']]
output = {'recordedAt':datetime.datetime.now().astimezone().isoformat(),'schema':'zhixu_security_test','checksPassed':7,
          'checks':['head committed while DB acknowledgement interrupted: job stays pending with persistent failure',
                    'fresh process re-exports and acknowledges same receipt',
                    'acknowledged digest equals authenticated latest head',
                    'original erasure audit and logical capacity unchanged',
                    'idle cycle updates heartbeat without advancing ledger sequence',
                    'storage failure after all acknowledgements: aggregate monitor unhealthy even with no pending work',
                    'restored storage revalidated without manufacturing another ledger version']}
(ROOT/'docs/evidence/ledger-worker-recovery.json').write_text(json.dumps(output,indent=2),encoding='utf-8')
print('Worker crash/retry recovery:7 checks passed.')
