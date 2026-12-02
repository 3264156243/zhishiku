"""Create a verified private snapshot of the local project data."""
import argparse
import datetime
from pathlib import Path
from project_data import ROOT, backup, load_config

parser = argparse.ArgumentParser()
parser.add_argument('--config', type=Path, default=ROOT / '.local/application.properties')
parser.add_argument('--output-dir', type=Path, default=ROOT / '.local/backups')
args = parser.parse_args()
config = load_config(args.config)
stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
folder = args.output_dir / (config['_schema'] + '_' + stamp)
result = backup(config, folder)
print('Verified private snapshot saved, objects=' + str(len(result['objects'])))
