CREATE TABLE document_metadata (
    document_id BIGINT PRIMARY KEY,
    source VARCHAR(512) NOT NULL DEFAULT '',
    attribution VARCHAR(120) NOT NULL DEFAULT '',
    effective_from DATETIME(6) NULL,
    expires_at DATETIME(6) NULL,
    replacement_document_id BIGINT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY(document_id) REFERENCES knowledge_document(id),
    FOREIGN KEY(replacement_document_id) REFERENCES knowledge_document(id),
    INDEX idx_metadata_replacement(replacement_document_id),
    INDEX idx_metadata_updated(updated_at)
);
INSERT INTO document_metadata(document_id,updated_at)
SELECT id,created_at FROM knowledge_document;
