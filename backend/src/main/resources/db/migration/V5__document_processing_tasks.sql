ALTER TABLE knowledge_document ADD COLUMN object_key VARCHAR(128);
ALTER TABLE knowledge_document ADD COLUMN media_type VARCHAR(100) NOT NULL DEFAULT 'text/plain';
ALTER TABLE knowledge_document ADD COLUMN parse_state VARCHAR(20) NOT NULL DEFAULT 'READY';
ALTER TABLE knowledge_document ADD COLUMN locations_json LONGTEXT;
ALTER TABLE knowledge_document ADD COLUMN warnings_json LONGTEXT;
CREATE TABLE document_task (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id BIGINT NOT NULL UNIQUE,
    actor_id BIGINT NOT NULL,
    format VARCHAR(12) NOT NULL,
    state VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
    attempts INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 4,
    version BIGINT NOT NULL DEFAULT 0,
    lease_token VARCHAR(64),
    lease_until TIMESTAMP(6),
    next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    error_code VARCHAR(40),
    error_message VARCHAR(500),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (document_id) REFERENCES knowledge_document(id),
    FOREIGN KEY (actor_id) REFERENCES app_user(id),
    INDEX idx_task_dispatch (state,next_attempt_at)
);
