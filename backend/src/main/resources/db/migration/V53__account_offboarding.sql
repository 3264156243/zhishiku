CREATE TABLE account_offboarding (
    request_id CHAR(36) PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    source_id BIGINT NOT NULL,
    successor_id BIGINT NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    library_ids LONGTEXT NOT NULL,
    completed_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (actor_id) REFERENCES app_user(id),
    FOREIGN KEY (source_id) REFERENCES app_user(id),
    FOREIGN KEY (successor_id) REFERENCES app_user(id),
    INDEX idx_offboarding_source (source_id,completed_at)
);
