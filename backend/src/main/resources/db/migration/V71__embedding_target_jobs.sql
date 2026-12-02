CREATE TABLE embedding_target_job (
    generation_id VARCHAR(36) PRIMARY KEY,
    document_id BIGINT NOT NULL,
    library_id BIGINT NOT NULL,
    actor VARCHAR(100) NOT NULL,
    actor_auth_version BIGINT NOT NULL,
    state VARCHAR(20) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    attempts INT NOT NULL DEFAULT 0,
    lease_token VARCHAR(36),
    lease_until TIMESTAMP(6),
    next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    error_code VARCHAR(40),
    CONSTRAINT fk_target_job_generation FOREIGN KEY (generation_id,document_id) REFERENCES embedding_target_generation(id,document_id) ON DELETE CASCADE
);
CREATE INDEX idx_target_job_due ON embedding_target_job(state,next_attempt_at);
