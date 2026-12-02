"""Restore actual personal expiry acknowledgements in the disposable database."""
import importlib.util
import json
import socket
import uuid
from project_data import ROOT, audit, backup, load_config, sql

spec = importlib.util.spec_from_file_location('governance_restore', ROOT / 'tools/restore-test.py')
restore_module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(restore_module)


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0, 'Stop isolated application first'
    ack_query = 'SELECT user_id,document_id,expires_at,stage,acknowledged_at FROM governance_todo_acknowledgement ORDER BY user_id,document_id,expires_at,stage;'
    metadata_query = 'SELECT document_id,effective_from,expires_at,replacement_document_id,updated_at FROM document_metadata ORDER BY document_id;'
    audit_query = "SELECT id,actor,action,resource_type,resource_id FROM audit_event WHERE action='GOVERNANCE_TODO_ACKNOWLEDGED' ORDER BY id;"
    before = {name: sql(config, query) for name, query in [('acks', ack_query), ('metadata', metadata_query), ('audit', audit_query)]}
    assert before['acks'] and before['audit'], 'Run governance browser fixtures first'
    dev = load_config(ROOT / '.local/application.properties')
    documents_query = 'SELECT id,version,SHA2(title,256),sha256 FROM knowledge_document ORDER BY id;'
    dev_before = sql(dev, documents_query)
    folder = ROOT / '.local/backups' / ('governance_' + uuid.uuid4().hex)
    manifest = backup(config, folder)
    assert audit(config)['valid']
    sql(config, "START TRANSACTION; DELETE FROM governance_todo_acknowledgement; UPDATE document_metadata SET expires_at=NULL; COMMIT;")
    assert sql(config, ack_query) == []
    restored = restore_module.restore(folder, config_path, ROOT / '.local/restore-drill' / ('governance_' + uuid.uuid4().hex))
    assert sql(config, ack_query) == before['acks']
    assert sql(config, metadata_query) == before['metadata']
    assert sql(config, audit_query) == before['audit']
    restored_audit = audit(load_config(restored['config']))
    assert restored_audit['valid'] and restored_audit['verifiedObjects'] == len(manifest['objects'])
    assert sql(dev, documents_query) == dev_before
    checks = ['personal event keys and acknowledgement timestamps restored exactly', 'document validity metadata restored exactly', 'independent acknowledgement audit restored', 'referenced original objects verified after restore', 'development documents unchanged']
    result = {'date': '2026-11-14', 'schema': 'zhixu_security_test', 'scope': 'actual backup, mutation and SQL-level restore; no browser acceptance claim',
              'passed': len(checks), 'failed': 0, 'acknowledgements': len(before['acks']),
              'checks': [{'name': name, 'result': 'passed'} for name in checks]}
    (ROOT / 'docs/evidence/governance-restore-summary.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Governance acknowledgement backup and restore: 5 checks passed.')


if __name__ == '__main__':
    main()
