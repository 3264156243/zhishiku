"""Set deterministic timestamps only on the isolated REQ-033 acceptance documents."""
import datetime
import json
import sys
from pathlib import Path

from project_data import load_config, sql

root = Path(__file__).resolve().parents[1]
config = load_config(root / '.local/e2e.properties')
assert config['_schema'] == 'zhixu_security_test'
rows = json.load(sys.stdin)
assert len(rows) == 10
updates = []
for row in rows:
    identifier = row['id']
    assert type(identifier) is int and identifier > 0
    instant = datetime.datetime.fromisoformat(row['at'].replace('Z', '+00:00'))
    assert instant.tzinfo is not None
    utc = instant.astimezone(datetime.timezone.utc).strftime('%Y-%m-%d %H:%M:%S.%f')
    valid = sql(config, f"SELECT COUNT(*) FROM knowledge_document d JOIN app_user u ON u.id=d.author_id WHERE d.id={identifier} AND d.title LIKE '筛选验收资料%' AND u.username LIKE 'qa_scoped_filters_%'")
    assert valid == [['1']]
    updates.append(f"UPDATE document_metadata SET updated_at='{utc}' WHERE document_id={identifier};")
assert len({row['id'] for row in rows}) == 10
sql(config, "SET time_zone='+00:00'; START TRANSACTION; " + ' '.join(updates) + ' COMMIT;')
print('10 isolated acceptance document timestamps set.')
