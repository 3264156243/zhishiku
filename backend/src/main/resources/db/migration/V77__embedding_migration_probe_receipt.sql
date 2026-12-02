CREATE TABLE embedding_migration_probe_receipt (
    library_id BIGINT NOT NULL,
    target_version BIGINT NOT NULL,
    attempt_id VARCHAR(36) NOT NULL,
    passed BOOLEAN,
    checked_at TIMESTAMP(6),
    PRIMARY KEY (library_id, target_version),
    CONSTRAINT fk_migration_probe_target FOREIGN KEY (library_id,target_version)
        REFERENCES embedding_migration_target(library_id,version_no) ON DELETE CASCADE
);
