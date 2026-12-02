CREATE TABLE document_retention_hold (
    document_id BIGINT PRIMARY KEY,
    active BOOLEAN NOT NULL,
    version BIGINT NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    changed_by VARCHAR(200) NOT NULL,
    changed_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT fk_retention_hold_document FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE
);

-- No parent FK: a rejected operation must be recorded in an independent transaction.
CREATE TABLE document_retention_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id BIGINT NOT NULL,
    library_id BIGINT NOT NULL,
    hold_version BIGINT NOT NULL,
    action VARCHAR(32) NOT NULL,
    actor VARCHAR(64) NOT NULL,
    actor_name VARCHAR(200) NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL
);
CREATE INDEX idx_retention_event_document ON document_retention_event(document_id,id);
