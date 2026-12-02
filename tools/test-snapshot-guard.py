"""Exercise the snapshot guard's completion and connection-loss handling."""
import json
import uuid
import project_data as data

config = data.load_config(data.ROOT / '.local/e2e.properties')
if config['_schema'] != 'zhixu_security_test':
    raise ValueError('Dedicated test schema required.')
normal = data.ROOT / '.local/backups' / ('guard_ok_' + uuid.uuid4().hex)
data.backup(config, normal)
assert (normal / 'manifest.json').is_file()
checks = [{'name': '快照持锁完成后确认连接并生成完成清单', 'result': 'passed'}]
original_popen = data.subprocess.Popen
original_backup = data.backup_locked
guard_processes = []


def capture_process(args, *positional, **keywords):
    process = original_popen(args, *positional, **keywords)
    if '--unbuffered' in args:
        guard_processes.append(process)
    return process


def lose_guard(*args):
    manifest = original_backup(*args)
    guard_processes[0].kill()
    guard_processes[0].wait(timeout=5)
    return manifest


failed = data.ROOT / '.local/backups' / ('guard_lost_' + uuid.uuid4().hex)
data.subprocess.Popen = capture_process
data.backup_locked = lose_guard
try:
    rejected = False
    try:
        data.backup(config, failed)
    except RuntimeError:
        rejected = True
    assert rejected and not (failed / 'manifest.json').exists()
finally:
    data.subprocess.Popen = original_popen
    data.backup_locked = original_backup
    for process in guard_processes:
        if process.stdin:
            process.stdin.close()
checks.append({'name': '快照锁连接失效时拒绝生成完成清单', 'result': 'passed'})
(data.ROOT / 'docs/evidence/snapshot-guard-checks.json').write_text(json.dumps({'date': '2026-11-14', 'database': 'zhixu_security_test', 'passed': len(checks), 'failed': 0, 'checks': checks}, ensure_ascii=False, indent=2), encoding='utf-8')
print(str(len(checks)) + ' actual MySQL snapshot guard checks passed.')
