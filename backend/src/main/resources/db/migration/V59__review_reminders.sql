CREATE TABLE document_review_reminder (
    document_id BIGINT NOT NULL,
    revision_number BIGINT NOT NULL,
    source_version BIGINT NOT NULL,
    sender_id BIGINT NOT NULL,
    sequence_number BIGINT NOT NULL,
    sent_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (document_id, revision_number),
    CONSTRAINT fk_review_reminder_document FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE
);
