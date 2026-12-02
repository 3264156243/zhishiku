CREATE TABLE data_recovery_state (
 id INT PRIMARY KEY,
 instance_id CHAR(36) NOT NULL,
 ledger_enabled BOOLEAN NOT NULL DEFAULT FALSE,
 applied_ledger_sha256 CHAR(64)
);
