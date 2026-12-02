"""Reset ONLY the dedicated disposable MySQL schema for browser verification."""
import os
import base64
import secrets
import subprocess
import sys
from pathlib import Path

root = Path(__file__).resolve().parents[1]
path = root / '.local/test.properties'
config = dict(line.split('=', 1) for line in path.read_text(encoding='utf-8').splitlines() if '=' in line)
if config['spring.datasource.url'].split('?', 1)[0] != 'jdbc:mysql://127.0.0.1:3306/zhixu_security_test':
    raise SystemExit('Refusing to reset a database other than zhixu_security_test')
tables = ["embedding_target_chunk", "embedding_target_generation", "embedding_migration_target", "embedding_snapshot_chunk", "embedding_index_snapshot", "embedding_index_publication", "embedding_job_stage", "embedding_job", "embedding_update_policy", "purge_object_cleanup", "document_purge", "document_retention_event", "document_retention_hold", "account_offboarding", "evaluation_question", "evaluation_snapshot", "evaluation_set", "knowledge_gap", "usage_metric", "library_group_grant", "user_group_member", "user_group_department", "user_group_account", "user_group", "library_access_request", "library_access_entry", "document_edit_lease", "reader_annotation", "workspace_notification_read", "comment_mention", "document_comment", "document_share", "connector_run", "connector_item", "connector_cursor", "library_department_grant", "webhook_delivery", "webhook_subscription", "api_credential", 'model_call', 'model_account_quota', 'document_provenance_source', 'document_provenance_library', 'note_library_submission', 'personal_note_origin', 'personal_note_tag', 'personal_note_folder', 'personal_note_group', 'conversation_turn', 'knowledge_conversation', 'personal_document_favorite', 'personal_search_history', 'library_reminder_policy', 'document_metadata_history', 'governance_todo_acknowledgement', 'document_metadata', 'document_search_chunk', 'audit_event', 'note_revision', 'personal_note', 'document_tag', 'document_text_chunk', 'revision_text_chunk', 'document_revision', 'document_acl', 'document_task', 'upload_chunk', 'upload_session', 'knowledge_document', 'library_tag', 'library_folder', 'library_member', 'knowledge_library', 'password_history', 'app_user', 'department']
tables.insert(0, 'embedding_target_job')
tables.insert(1, 'embedding_library_batch')
tables[:0] = ['web_capture_result', 'web_capture_request', 'purge_ledger_outbox', 'embedding_library_snapshot_member', 'embedding_library_snapshot', 'embedding_migration_probe_receipt']
probe = subprocess.run([r'C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe', '--host=127.0.0.1', '--port=3306',
                         '--user='+config['spring.datasource.username'], '--database=zhixu_security_test', '--batch', '--skip-column-names'],
                        input='SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE();',
                        encoding='utf-8', capture_output=True, env=dict(os.environ, MYSQL_PWD=config['spring.datasource.password']))
if probe.returncode:
    raise SystemExit('Dedicated test schema inspection failed; secrets suppressed.')
existing = set(probe.stdout.strip().splitlines())
tables = [
    table for table in ["account_audit_scope", "data_recovery_state", "directory_sync_run", "directory_identity", "evaluation_answer_review", "evaluation_permission_trial", "evaluation_retrieval_result", "evaluation_run", *tables]
    if table in existing
]
preparation = ['START TRANSACTION;']
if 'purge_ledger_worker_state' in existing:
    preparation.append('UPDATE purge_ledger_worker_state SET last_seen_at=NULL,last_success_at=NULL,last_code=NULL WHERE id=1;')
if 'directory_sync_cursor' in existing:
    preparation.append('UPDATE directory_sync_cursor SET cursor_value=0 WHERE id=1;')
if 'usage_collection_state' in existing:
    preparation.append('UPDATE usage_collection_state SET started_at=CURRENT_TIMESTAMP(6) WHERE id=1;')
if 'managed_answer_provider' in existing:
    preparation.append('UPDATE managed_answer_provider SET version_no=0,base_url=NULL,engine=NULL,library_id=NULL,encrypted_key=NULL,enabled=FALSE,tested=FALSE,last_test_at=NULL WHERE id=1;')
if 'model_configuration' in existing:
    preparation.append("UPDATE model_configuration SET published_revision=NULL,version=0,top_k=3,search_mode='fulltext',temperature=0,context_budget=16000,change_note='';")
    preparation.append('DELETE FROM model_configuration_revision;')
if 'model_prompt_template' in existing:
    preparation.append("UPDATE model_prompt_template SET published_revision=NULL,version=0,system_prompt='',business_prompt='',change_note='';")
    preparation.append('DELETE FROM model_prompt_revision;')
if 'department' in existing:
    preparation.append('UPDATE department SET parent_id=NULL;')
if 'library_folder' in existing:
    preparation.append('UPDATE library_folder SET parent_id=NULL;')
preparation.extend('DELETE FROM '+table+';' for table in tables)
preparation.append('COMMIT;')
result = subprocess.run([r'C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe', '--host=127.0.0.1', '--port=3306',
                         '--user='+config['spring.datasource.username'], '--database=zhixu_security_test'],
                        input='\n'.join(preparation),
                        encoding='utf-8', capture_output=True, env=dict(os.environ, MYSQL_PWD=config['spring.datasource.password']))
if result.returncode:
    raise SystemExit('Dedicated browser test database reset failed; secrets suppressed.')
storage = Path(config.get('knowledge.storage.root', str(root / '.local/test-storage')))
if not storage.is_absolute():
    storage = root / 'backend' / storage
storage = storage.resolve()
private = (root / '.local').resolve()
if storage.parent != private or storage.name != 'test-storage' or not private.is_relative_to(root.resolve()):
    raise SystemExit('Refusing to clean objects outside the dedicated project test-storage directory.')
if storage.exists():
    import re
    for item in storage.iterdir():
        if item.is_file() and re.fullmatch('[a-f0-9]{32}([.]part)?', item.name):
            item.unlink()
config['knowledge.bootstrap.password'] = secrets.token_urlsafe(24)
(root / '.local/e2e.properties').write_text('\n'.join(key+'='+value for key,value in config.items())+'\n', encoding='utf-8')
(root / '.local/.env.e2e').write_text('KNOWLEDGE_API_TARGET=http://127.0.0.1:8081\n', encoding='utf-8')
print('Prepared isolated MySQL browser fixtures; development database unchanged.')
if '--managed-answer' in sys.argv[1:]:
    provider = root / '.local/answer-provider.properties'
    private_config = dict(line.split('=',1) for line in provider.read_text(encoding='utf-8').splitlines() if '=' in line)
    endpoint = private_config['knowledge.answer.base-url']
    if not endpoint.startswith('https://') or ',' in endpoint or any(ch.isspace() for ch in endpoint):
        raise SystemExit('The isolated verification requires one private HTTPS endpoint')
    master = base64.b64encode(secrets.token_bytes(32)).decode('ascii')
    (root / '.local/e2e-managed-answer.properties').write_text(
        'knowledge.answer.management-enabled=true\n'
        'knowledge.answer.approved-endpoints='+endpoint+'\n'
        'knowledge.answer.encryption-key='+master+'\n', encoding='utf-8')
if '--real-answer' in sys.argv[1:] or '--synthetic-answer' in sys.argv[1:] or '--index-jobs' in sys.argv[1:]:
    if '--real-answer' in sys.argv[1:] and not (root / '.local/answer-provider.properties').is_file():
        raise SystemExit('Missing private answer-provider configuration')
    next_id = subprocess.run(
        [r'C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe', '--host=127.0.0.1', '--port=3306',
         '--user='+config['spring.datasource.username'], '--database=zhixu_security_test', '--batch', '--skip-column-names'],
        input="SET SESSION information_schema_stats_expiry=0; SELECT AUTO_INCREMENT FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='knowledge_library';",
        encoding='utf-8', capture_output=True, env=dict(os.environ, MYSQL_PWD=config['spring.datasource.password']))
    value = next_id.stdout.strip()
    if next_id.returncode or not value.isascii() or not value.isdecimal() or int(value) < 1:
        raise SystemExit('Could not bind the provider to the synthetic fixture library')
    (root / ('.local/e2e-index-library-id' if '--index-jobs' in sys.argv[1:] else '.local/e2e-answer-library-id')).write_text(value, encoding='ascii')

    if '--embedding' in sys.argv[1:]:
        increment = subprocess.run(
            [r'C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe', '--host=127.0.0.1', '--port=3306',
             '--user='+config['spring.datasource.username'], '--database=zhixu_security_test', '--batch', '--skip-column-names'],
            input="SELECT @@auto_increment_increment;",
            encoding='utf-8', capture_output=True, env=dict(os.environ, MYSQL_PWD=config['spring.datasource.password']))
        step = increment.stdout.strip()
        if increment.returncode or not step.isascii() or not step.isdecimal() or int(step) < 1:
            raise SystemExit('Could not reserve the second synthetic library ID')
        identifiers = f"{value},{int(value) + int(step)}"
        (root / '.local/e2e-embedding-library-ids').write_text(identifiers, encoding='ascii')
