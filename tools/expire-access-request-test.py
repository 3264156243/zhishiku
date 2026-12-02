"""Advance one approved grant to expiry ONLY in the disposable browser schema."""
import argparse
from pathlib import Path
from project_data import load_config, sql

parser = argparse.ArgumentParser()
parser.add_argument('request_id', type=int)
args = parser.parse_args()
root = Path(__file__).resolve().parents[1]
config = load_config(root / '.local/e2e.properties')
assert config['_schema'] == 'zhixu_security_test' and args.request_id > 0
sql(config, f"UPDATE library_access_request SET expires_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE id={args.request_id} AND state='APPROVED';")
assert sql(config, f"SELECT COUNT(*) FROM library_access_request WHERE id={args.request_id} AND state='APPROVED' AND expires_at<CURRENT_TIMESTAMP(6);") == [['1']]
print('One disposable test grant expired; development database unchanged.')
