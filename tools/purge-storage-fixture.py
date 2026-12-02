"""Temporarily replace one queued TEST object with a directory, then restore it."""
import argparse
import hashlib
from project_data import ROOT, load_config, sql, storage_root

parser=argparse.ArgumentParser()
parser.add_argument('--document',type=int,required=True)
parser.add_argument('--mode',choices=['block','restore'],required=True)
args=parser.parse_args()
config=load_config(ROOT/'.local/e2e.properties')
assert config['_schema']=='zhixu_security_test' and args.document>0
rows=sql(config,f"SELECT object_key,sha256 FROM purge_object_cleanup WHERE document_id={args.document};")
assert len(rows)==1 and len(rows[0][0])==32 and all(c in '0123456789abcdef' for c in rows[0][0])
folder=storage_root(config).resolve();target=folder/rows[0][0]
park=(ROOT/'.local'/f'purge-fixture-{args.document}.bin').resolve()
assert target.parent==folder and park.parent==(ROOT/'.local').resolve()
assert folder.is_relative_to(ROOT.resolve())
if args.mode=='block':
 assert target.is_file() and not target.is_symlink() and not park.exists()
 assert hashlib.sha256(target.read_bytes()).hexdigest()==rows[0][1]
 target.replace(park);target.mkdir()
else:
 assert target.is_dir() and not target.is_symlink() and not any(target.iterdir()) and park.is_file()
 target.rmdir();park.replace(target)
print('Isolated object fixture '+args.mode+' completed.')
