CREATE TABLE governance_todo_acknowledgement (
    user_id BIGINT NOT NULL,
    document_id BIGINT NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    stage VARCHAR(16) NOT NULL,
    acknowledged_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY(user_id,document_id,expires_at,stage),
    FOREIGN KEY(user_id) REFERENCES app_user(id) ON DELETE CASCADE,
    FOREIGN KEY(document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE,
    INDEX idx_todo_ack_document(document_id)
);
CREATE INDEX idx_metadata_expiry ON document_metadata(expires_at);
