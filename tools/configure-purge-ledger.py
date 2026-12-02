"""Prepare the local developer's private automatic exporter; never print its key."""
import json
from pathlib import Path
import uuid
from project_data import ROOT, load_config, tables
from purge_ledger import anchor, atomic, initialize, load_latest

config = load_config(ROOT/'.local/application.properties')
assert config['_schema'] == 'zhixu_dev'
if 'purge_ledger_outbox' not in tables(config):
    raise ValueError('Start the migrated V63 application before configuring automatic output.')
settings = ROOT/'.local/purge-ledger-worker.json'
if settings.exists():
    vault = Path(json.loads(settings.read_text(encoding='utf-8'))['vault'])
    if load_latest(vault)[0]['instance'] != anchor(config):
        raise ValueError('Existing worker belongs to a different data instance; operator review required.')
else:
    vault = ROOT/'.local/independent-ledgers'/('development_'+uuid.uuid4().hex)
    initialize(config, vault)
    atomic(settings, {'vault': str(vault)})
print('Local automatic ledger output configured; key remains in its private directory.')
