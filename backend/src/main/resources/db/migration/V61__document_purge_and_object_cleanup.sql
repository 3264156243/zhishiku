-- No content FK: the minimal destruction receipt survives source-row maintenance.
CREATE TABLE document_purge (
 document_id BIGINT PRIMARY KEY,
 library_id BIGINT NOT NULL,
 request_id CHAR(36) NOT NULL,
 request_hash CHAR(64) NOT NULL,
 source_version BIGINT NOT NULL,
 actor VARCHAR(64) NOT NULL,
 actor_name VARCHAR(200) NOT NULL,
 reason VARCHAR(1000) NOT NULL,
 erased_at TIMESTAMP(6) NOT NULL,
 logical_bytes BIGINT NOT NULL,
 versions_erased INT NOT NULL
);
CREATE INDEX idx_document_purge_library ON document_purge(library_id,document_id);
CREATE TABLE purge_object_cleanup (
 document_id BIGINT NOT NULL,
 object_key CHAR(32) NOT NULL,
 sha256 CHAR(64) NOT NULL,
 byte_size BIGINT NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 attempts INT NOT NULL DEFAULT 0,
 next_attempt_at TIMESTAMP(6) NOT NULL,
 last_code VARCHAR(40),
 completed_at TIMESTAMP(6),
 PRIMARY KEY(document_id,object_key),
 FOREIGN KEY(document_id) REFERENCES document_purge(document_id) ON DELETE CASCADE
);
CREATE INDEX idx_purge_cleanup_due ON purge_object_cleanup(state,next_attempt_at);
