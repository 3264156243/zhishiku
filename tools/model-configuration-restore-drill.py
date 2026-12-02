"""Actual model configuration and conversation-binding recovery in disposable MySQL."""
import importlib.util
import json
import socket
import subprocess
import time
import urllib.request
import uuid
from project_data import ROOT, audit, backup, load_config, sql

spec = importlib.util.spec_from_file_location('model_configuration_restore', ROOT / 'tools/restore-test.py')
restore_module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(restore_module)


def main():
    config_path = ROOT / '.local/e2e.properties'
    config = load_config(config_path)
    assert config['_schema'] == 'zhixu_security_test'
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8081)) != 0
    queries = {
        'configuration': 'SELECT * FROM model_configuration ORDER BY id;',
        'revisions': 'SELECT * FROM model_configuration_revision ORDER BY revision;',
        'turns': 'SELECT * FROM conversation_turn ORDER BY id;',
        'conversations': 'SELECT * FROM knowledge_conversation ORDER BY id;',
        'notes': 'SELECT * FROM personal_note ORDER BY id;',
        'documents': 'SELECT id,version,content_revision,SHA2(title,256),sha256,byte_size,SHA2(content,256),status FROM knowledge_document ORDER BY id;',
        'audit': 'SELECT * FROM audit_event ORDER BY id;'}
    before = {name: sql(config, query) for name, query in queries.items()}
    assert len(before['revisions']) >= 12 and before['turns'] and before['audit'], 'Run model configuration browser fixtures first'
    dev = load_config(ROOT / '.local/application.properties')
    dev_before = sql(dev, queries['documents'])
    snapshot = ROOT / '.local/backups' / ('model_configuration_' + uuid.uuid4().hex)
    manifest = backup(config, snapshot)
    assert audit(config)['valid']
    sql(config, "START TRANSACTION; UPDATE model_configuration SET published_revision=NULL,top_k=49,version=version+9; UPDATE model_configuration_revision SET context_budget=64000,fingerprint=REPEAT('0',64); UPDATE conversation_turn SET configuration_source=NULL,configuration_revision=NULL,configuration_fingerprint=NULL,retrieval_top_k=NULL,answer='restore-mutated'; DELETE FROM audit_event; COMMIT;")
    assert sql(config, queries['configuration']) != before['configuration']
    assert sql(config, queries['turns']) != before['turns']
    destination = ROOT / '.local/restore-drill' / ('model_configuration_' + uuid.uuid4().hex)
    restored = restore_module.restore(snapshot, config_path, destination)
    assert all(sql(config, query) == before[name] for name, query in queries.items())
    verified_objects = audit(load_config(restored['config']))
    assert verified_objects['valid'] and verified_objects['verifiedObjects'] == len(manifest['objects'])
    process = None
    try:
        with (destination / 'backend.log').open('wb') as log:
            process = subprocess.Popen([r'D:\APP\java\java_21\bin\java.exe', '-Dfile.encoding=UTF-8', '-jar',
                str(ROOT / 'backend/target/knowledge-backend-0.1.0-SNAPSHOT.jar'), '--server.port=8081',
                '--spring.config.import=file:' + restored['config'].replace('\\', '/')], cwd=ROOT / 'backend',
                stdout=log, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            for _ in range(90):
                assert process.poll() is None, 'Inspect private restore log'
                try:
                    with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            break
                except Exception:
                    time.sleep(.5)
            else:
                raise RuntimeError('Restored service startup timeout')
            verified = subprocess.run([r'C:\Program Files\nodejs\node.exe',
                str(ROOT / 'tools/model-configuration-restore-verify.cjs'), restored['config']],
                cwd=ROOT, timeout=120, capture_output=True)
            if verified.returncode:
                (destination / 'verify-error.log').write_bytes(verified.stderr)
                raise RuntimeError('Restored model configuration API verification failed; inspect private restore log')
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            process.wait(timeout=30)
    assert sql(dev, queries['documents']) == dev_before
    checks = ['snapshot includes complete model configuration, revisions, active pointers and historical turn bindings',
        'actual configuration/turn mutation and audit deletion restored every saved field',
        'original object integrity verified',
        'authenticated administrator and member APIs preserve configuration, history and privacy after restore',
        'development data unchanged']
    result = {'date': '2026-11-15', 'schema': 'zhixu_security_test', 'passed': len(checks), 'failed': 0,
        'revisionRows': len(before['revisions']), 'verifiedOriginals': len(manifest['objects']),
        'checks': [{'name': name, 'result': 'passed'} for name in checks],
        'scope': 'actual disposable database mutation, backup restore and logged-in administrator/member API verification'}
    (ROOT / 'docs/evidence/model-configuration-restore-summary.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Model configuration restore: 5 checks passed, including administrator/member API verification.')


if __name__ == '__main__':
    main()
