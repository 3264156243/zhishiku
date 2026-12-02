"""Private fixture for the isolated browser worker test."""
import json
import uuid
from project_data import ROOT, load_config
from purge_ledger import initialize

config = load_config(ROOT/'.local/e2e.properties')
assert config['_schema'] == 'zhixu_security_test'
vault = ROOT/'.local/independent-ledgers'/('worker_'+uuid.uuid4().hex)
initialize(config, vault)
(ROOT/'.local/ledger-worker-fixture.json').write_text(json.dumps({'vault': str(vault)}), encoding='utf-8')
print('Independent test worker vault initialized.')
