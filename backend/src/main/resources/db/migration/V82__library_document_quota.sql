ALTER TABLE knowledge_library ADD COLUMN document_limit INT NOT NULL DEFAULT 0;
ALTER TABLE knowledge_library ADD CONSTRAINT ck_library_document_limit CHECK (document_limit >= 0);
CREATE INDEX idx_upload_library_state ON upload_session (library_id, state);
