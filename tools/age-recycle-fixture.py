"""Age one already-recycled fixture in the dedicated test schema; never touches development data."""
import argparse
from project_data import ROOT, load_config, sql

parser = argparse.ArgumentParser()
parser.add_argument('--document', type=int, required=True)
args = parser.parse_args()
config = load_config(ROOT / '.local/e2e.properties')
assert config['_schema'] == 'zhixu_security_test' and args.document > 0
rows = sql(config, f"UPDATE knowledge_document SET deleted_at=DATE_SUB(CURRENT_TIMESTAMP(6),INTERVAL 31 DAY) WHERE id={args.document} AND deleted_at IS NOT NULL; SELECT ROW_COUNT();")
assert rows == [['1']], 'Expected exactly one recycled fixture'
print('Isolated expired recovery fixture prepared.')
