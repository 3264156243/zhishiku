CREATE TABLE document_review_assignment (
 document_id BIGINT NOT NULL,
 revision_number BIGINT NOT NULL,
 reviewer_id BIGINT NULL,
 round_number BIGINT NOT NULL,
 version BIGINT NOT NULL,
 PRIMARY KEY(document_id,revision_number),
 FOREIGN KEY(document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE
);
CREATE TABLE document_review_event (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 document_id BIGINT NOT NULL,
 revision_number BIGINT NOT NULL,
 round_number BIGINT NOT NULL,
 action VARCHAR(24) NOT NULL,
 actor_name VARCHAR(120) NOT NULL,
 reviewer_name VARCHAR(120) NULL,
 reason VARCHAR(500) NULL,
 source_version BIGINT NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE
);
CREATE INDEX idx_review_event_target ON document_review_event(document_id,revision_number,id);
ALTER TABLE document_review_reminder ADD COLUMN assignment_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE document_review_reminder ADD COLUMN recipient_reviewer_id BIGINT NULL;
-- No invented assignments or approval history for pre-migration pending work.
