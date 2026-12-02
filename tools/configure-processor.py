"""Configure project-local parser credentials without printing secrets."""
from pathlib import Path
import secrets

root = Path(__file__).resolve().parents[1]
private = root / '.local'
if not (private / 'application.properties').exists():
    raise SystemExit('Create the project-local application.properties before configuring the document service.')
token_path = private / 'processor.token'
if not token_path.exists():
    token_path.write_text(secrets.token_urlsafe(48), encoding='utf-8')
token = token_path.read_text(encoding='utf-8').strip()
for filename, port, storage in [('application.properties', 8088, 'storage'),
                                 ('test.properties', 8089, 'test-storage')]:
    path = private / filename
    if not path.exists():
        continue
    config = dict(line.split('=', 1) for line in path.read_text(encoding='utf-8-sig').splitlines()
                  if '=' in line and not line.startswith('#'))
    config.update({'knowledge.parser.base-url': f'http://127.0.0.1:{port}',
                   'knowledge.parser.token': token,
                   'knowledge.storage.root': '../.local/' + storage})
    path.write_text('\n'.join(key + '=' + value for key, value in config.items()) + '\n', encoding='utf-8')
print('Project-local document service configuration ready.')
