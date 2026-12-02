"""No database required: independent ledger trust and append-only merge checks."""
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import subprocess
import sys
import unittest
from contextlib import nullcontext
from unittest.mock import patch
import uuid

import purge_ledger as ledger


class LedgerTrustTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.vault = Path(self.temp.name) / 'vault'
        self.instance = str(uuid.uuid4())
        self.record = {'receipt': {'document_id': 10, 'library_id': 2, 'request_id': str(uuid.uuid4()),
                                  'request_hash': 'a'*64, 'source_version': 4, 'actor': 'admin',
                                  'actor_name': '管理员', 'reason': "销毁\n'测试\\\t", 'erased_at': '2026-11-17 01:00:00.000001',
                                  'logical_bytes': 20, 'versions_erased': 1},
                       'identity': {'library': 2, 'author': 1, 'created': '2026-01-01 01:00:00.000001'},
                       'objects': [{'key': 'b'*32, 'sha256': 'c'*64, 'bytes': 20}]}
        self.rows = []
        self.mocks = [patch.object(ledger, 'anchor', return_value=self.instance),
                      patch.object(ledger, 'tables', return_value=set()),
                      patch.object(ledger, 'snapshot_guard', return_value=nullcontext()),
                      patch.object(ledger, 'sql', return_value=[]),
                      patch.object(ledger, 'collect', side_effect=lambda _: copy.deepcopy(self.rows))]
        for mock in self.mocks:
            mock.start()
        ledger.initialize({}, self.vault)

    def tearDown(self):
        for mock in reversed(self.mocks):
            mock.stop()
        self.temp.cleanup()

    def append(self):
        self.rows = [copy.deepcopy(self.record)]
        return ledger.export({}, self.vault)

    def test_receipt_text_roundtrips_without_original_payload(self):
        self.append()
        value, _ = ledger.load_latest(self.vault)
        self.assertEqual([self.record], value['records'])
        self.assertNotIn('content', json.dumps(value))

    def test_modified_ledger_rejected_even_with_recomputed_unsigned_digest(self):
        self.append()
        value = ledger.read_json(self.vault / 'ledger-2.json')
        value['payload']['records'][0]['receipt']['document_id'] = 11
        ledger.atomic(self.vault / 'ledger-2.json', value)
        # Authenticated head still rejects content; rewriting a plain checksum is insufficient.
        with self.assertRaises(ValueError):
            ledger.load_latest(self.vault)

    def test_modified_signed_payload_rejected(self):
        signed = ledger.envelope({'a': 1}, b'x'*32)
        signed['payload']['a'] = 2
        with self.assertRaises(ValueError):
            ledger.authenticate(signed, b'x'*32)

    def test_wrong_key_rejected(self):
        self.append()
        (self.vault / 'key.bin').write_bytes(b'z'*32)
        with self.assertRaises(ValueError):
            ledger.load_latest(self.vault)

    def test_old_file_cannot_replace_latest_file(self):
        self.append()
        (self.vault / 'ledger-2.json').write_bytes((self.vault / 'ledger-1.json').read_bytes())
        with self.assertRaises(ValueError):
            ledger.load_latest(self.vault)

    def test_export_after_old_database_restore_retains_previous_destructions(self):
        self.append()
        self.rows = []
        self.assertEqual(1, ledger.export({}, self.vault)['records'])
        self.assertEqual([self.record], ledger.load_latest(self.vault)[0]['records'])

    def test_conflicting_receipt_never_overwrites_head(self):
        self.append()
        head = (self.vault / 'head.json').read_bytes()
        self.rows[0]['receipt']['reason'] = '冲突'
        with self.assertRaises(ValueError):
            ledger.export({}, self.vault)
        self.assertEqual(head, (self.vault / 'head.json').read_bytes())

    def test_additional_restored_objects_merge_without_losing_known_objects(self):
        self.append()
        self.rows[0]['objects'] = [{'key': 'd'*32, 'sha256': 'e'*64, 'bytes': 9}]
        ledger.export({}, self.vault)
        self.assertEqual(2, len(ledger.load_latest(self.vault)[0]['records'][0]['objects']))

    def test_duplicate_json_fields_rejected(self):
        bad = Path(self.temp.name) / 'duplicate.json'
        bad.write_text('{"a":1,"a":2}')
        with self.assertRaises(ValueError):
            ledger.read_json(bad)

    def test_concurrent_export_lock_not_stolen(self):
        with ledger.vault_lock(self.vault):
            with self.assertRaises(FileExistsError):
                ledger.export({}, self.vault)

    def test_abandoned_lock_file_does_not_block_a_new_process(self):
        # The marker remains after normal exit or a crash; ownership belongs to the OS handle.
        (self.vault / '.export.lock').write_bytes(b'old-marker')
        with ledger.vault_lock(self.vault):
            pass

    def test_killed_process_releases_actual_export_lock(self):
        program = "from pathlib import Path; import sys,time; from purge_ledger import vault_lock; v=vault_lock(Path(sys.argv[1])); v.__enter__(); print('locked',flush=True); time.sleep(60)"
        process = subprocess.Popen([sys.executable, '-c', program, str(self.vault)],
                                   cwd=Path(ledger.__file__).parent, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                   text=True)
        try:
            self.assertEqual('locked', process.stdout.readline().strip())
            with self.assertRaises(FileExistsError):
                with ledger.vault_lock(self.vault):
                    pass
            process.kill()
            process.wait(timeout=5)
            with ledger.vault_lock(self.vault):
                pass
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=5)
            process.stdout.close()

    def test_invalid_object_key_and_duplicate_record_rejected(self):
        record = copy.deepcopy(self.record)
        record['objects'][0]['key'] = '../file'
        with self.assertRaises(ValueError):
            ledger.validate_record(record)
        self.append()
        payload, _ = ledger.load_latest(self.vault)
        payload['records'].append(copy.deepcopy(self.record))
        signed = ledger.envelope(payload, ledger.key_of(self.vault))
        ledger.atomic(self.vault / 'ledger-2.json', signed)
        ledger.atomic(self.vault / 'head.json', ledger.envelope({'sequence': 2, 'sha256': hashlib.sha256(ledger.canonical(signed)).hexdigest()}, ledger.key_of(self.vault)))
        with self.assertRaises(ValueError):
            ledger.load_latest(self.vault)


if __name__ == '__main__':
    unittest.main()
