CREATE TABLE web_capture_request (
    library_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    request_key VARCHAR(36) NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    state VARCHAR(16) NOT NULL,
    lease_token VARCHAR(36) NULL,
    lease_until TIMESTAMP(6) NULL,
    document_id BIGINT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (library_id, actor_id, request_key),
    FOREIGN KEY (library_id) REFERENCES knowledge_library(id),
    FOREIGN KEY (actor_id) REFERENCES app_user(id),
    FOREIGN KEY (document_id) REFERENCES knowledge_document(id),
    CONSTRAINT ck_capture_request_state CHECK (
        (state='RUNNING' AND lease_token IS NOT NULL AND lease_until IS NOT NULL AND document_id IS NULL)
        OR (state='FAILED' AND lease_token IS NULL AND lease_until IS NULL AND document_id IS NULL)
        OR (state='SUCCEEDED' AND lease_token IS NULL AND lease_until IS NULL AND document_id IS NOT NULL)
    )
);
CREATE INDEX ix_capture_request_document ON web_capture_request(document_id);

CREATE TABLE web_capture_result (
    document_id BIGINT PRIMARY KEY,
    title VARCHAR(200) NOT NULL,
    source_url VARCHAR(512) NOT NULL,
    final_url VARCHAR(512) NOT NULL,
    captured_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (document_id) REFERENCES knowledge_document(id)
);
