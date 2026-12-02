"""Persistent local outbox exporter. No web listener and no user-supplied command execution."""
import argparse
import datetime
import json
import re
from pathlib import Path
import time

from project_data import ROOT, load_config, sql
from purge_ledger import anchor, export, literal, load_latest


def cycle(config, vault):
    sql(config, 'UPDATE purge_ledger_worker_state SET last_seen_at=CURRENT_TIMESTAMP(6) WHERE id=1;')
    rows = sql(config, "SELECT document_id,request_hash FROM purge_ledger_outbox WHERE state='PENDING' "
               "AND next_attempt_at<=CURRENT_TIMESTAMP(6) ORDER BY next_attempt_at,document_id LIMIT 100;")
    try:
        if load_latest(vault)[0]['instance'] != anchor(config):
            raise ValueError('Output data identity mismatch.')
        sql(config, 'UPDATE purge_ledger_worker_state SET last_code=NULL WHERE id=1;')
        if not rows:
            return True
        # Recheck due work inside the shared guard. A concurrent exporter may have finished it.
        return export(config, vault, pending_only=True) is not False
    except Exception as failure:
        code = ('LEDGER_BUSY' if isinstance(failure, FileExistsError) else
                'LEDGER_UNVERIFIED' if isinstance(failure, ValueError) else 'LEDGER_UNAVAILABLE')
        statements = ['START TRANSACTION;', 'UPDATE purge_ledger_worker_state SET last_code='+literal(code)+' WHERE id=1;']
        for document, request_hash in rows:
            if not document.isdigit() or not re.fullmatch('[a-f0-9]{64}',request_hash):
                raise ValueError('Unexpected pending identity.')
            statements.append("UPDATE purge_ledger_outbox SET last_code=" + literal(code)
                              + ",next_attempt_at=TIMESTAMPADD(SECOND,LEAST(3600,30*POW(2,LEAST(attempts,7))),CURRENT_TIMESTAMP(6)),attempts=attempts+1 "
                              + f"WHERE document_id={int(document)} AND request_hash='{request_hash}' AND state='PENDING';")
        statements.append('COMMIT;')
        sql(config, ''.join(statements))
        return False


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--config', type=Path, default=ROOT/'.local/application.properties')
    parser.add_argument('--vault', type=Path)
    parser.add_argument('--once', action='store_true')
    parser.add_argument('--status', action='store_true')
    args = parser.parse_args()
    config = load_config(args.config)
    if args.status:
        rows = sql(config, "SELECT (SELECT COUNT(*) FROM purge_ledger_outbox WHERE state='PENDING'),"
                   "(SELECT COUNT(*) FROM purge_ledger_outbox WHERE state='PENDING' AND last_code IS NOT NULL),"
                   "(SELECT COALESCE(MAX(TIMESTAMPDIFF(SECOND,created_at,CURRENT_TIMESTAMP(6))),0) FROM purge_ledger_outbox WHERE state='PENDING'),"
                   "COALESCE(TIMESTAMPDIFF(SECOND,last_seen_at,CURRENT_TIMESTAMP(6)),999999),COALESCE(last_code,'OK') "
                   "FROM purge_ledger_worker_state WHERE id=1;")
        if len(rows) != 1:
            raise RuntimeError('Worker monitoring state unavailable.')
        pending, failed, age, seen, code = rows[0]
        print(json.dumps({'pending':int(pending),'failedPending':int(failed),'oldestPendingSeconds':int(age),
                          'workerHealthy':0<=int(seen)<=60 and code=='OK','workerCode':code}))
        return
    if not args.vault:
        parser.error('--vault is required when exporting.')
    while True:
        try:
            success = cycle(config, args.vault)
        except Exception:
            success = False
        if not success:
            # Do not log exception text, paths, credentials, reasons or document identifiers.
            print(datetime.datetime.now(datetime.timezone.utc).isoformat() + ' ledger sync pending; inspect authorized receipt status.', flush=True)
        if args.once:
            raise SystemExit(0 if success else 2)
        time.sleep(5)


if __name__ == '__main__':
    main()
