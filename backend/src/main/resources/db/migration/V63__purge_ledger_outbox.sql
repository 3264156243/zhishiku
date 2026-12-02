CREATE TABLE purge_ledger_outbox (
 document_id BIGINT PRIMARY KEY,
 request_hash CHAR(64) NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 attempts INT NOT NULL DEFAULT 0,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 last_code VARCHAR(40),
 synced_at TIMESTAMP(6),
 ledger_sha256 CHAR(64),
 retry_requested_at TIMESTAMP(6),
 FOREIGN KEY (document_id) REFERENCES document_purge(document_id) ON DELETE CASCADE
);
CREATE INDEX idx_purge_ledger_due ON purge_ledger_outbox(state,next_attempt_at);
INSERT INTO purge_ledger_outbox(document_id,request_hash)
 SELECT document_id,request_hash FROM document_purge;
CREATE TABLE purge_ledger_worker_state (
 id INT PRIMARY KEY,
 last_seen_at TIMESTAMP(6),
 last_code VARCHAR(40),
 last_success_at TIMESTAMP(6)
);
INSERT INTO purge_ledger_worker_state(id) VALUES (1);
