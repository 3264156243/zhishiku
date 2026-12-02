CREATE TABLE embedding_update_policy (
    library_id BIGINT NOT NULL PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT fk_embedding_policy_library FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE,
    CONSTRAINT fk_embedding_policy_actor FOREIGN KEY (actor_id) REFERENCES app_user(id) ON DELETE CASCADE
);
CREATE TABLE embedding_job (
    document_id BIGINT NOT NULL PRIMARY KEY,
    library_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    actor_auth_version BIGINT NOT NULL,
    content_revision BIGINT NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    source VARCHAR(12) NOT NULL,
    policy_version BIGINT,
    state VARCHAR(16) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    attempts INT NOT NULL DEFAULT 0,
    lease_token VARCHAR(36),
    lease_until TIMESTAMP(6),
    next_attempt_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    result_chunks INT NOT NULL DEFAULT 0,
    error_code VARCHAR(40),
    CONSTRAINT fk_embedding_job_document FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE,
    CONSTRAINT fk_embedding_job_library FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE,
    CONSTRAINT fk_embedding_job_actor FOREIGN KEY (actor_id) REFERENCES app_user(id) ON DELETE CASCADE
);
CREATE INDEX idx_embedding_job_schedule ON embedding_job(state,next_attempt_at,lease_until);
