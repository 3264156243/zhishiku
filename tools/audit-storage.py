"""Read-only verification of document, revision, task and upload object references."""
import argparse
import json
from pathlib import Path
from project_data import ROOT, audit, load_config

parser = argparse.ArgumentParser()
parser.add_argument('--config', type=Path, default=ROOT / '.local/application.properties')
parser.add_argument('--output', type=Path, default=ROOT / '.local/storage-audit.json')
args = parser.parse_args()
result = audit(load_config(args.config))
args.output.parent.mkdir(parents=True, exist_ok=True)
args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
print('Storage audit completed, verified=' + str(result['verifiedObjects']) + ', issues=' + str(len(result['issues']))
      + ', unreferenced=' + str(len(result['unreferenced'])))
raise SystemExit(0 if result['valid'] else 2)
