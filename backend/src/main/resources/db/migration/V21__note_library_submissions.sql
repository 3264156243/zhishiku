CREATE TABLE note_library_submission (
 document_id BIGINT PRIMARY KEY,
 owner_id BIGINT NOT NULL,
 note_id BIGINT NOT NULL,
 note_version BIGINT NOT NULL,
 library_id BIGINT NOT NULL,
 origin_json TEXT NULL,
 submitted_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE,
 UNIQUE KEY uq_note_submission(owner_id,note_id,note_version,library_id)
);
-- Observed source identifiers survive deletion, so missing sources continue to deny access.
CREATE TABLE document_provenance_library (
 document_id BIGINT NOT NULL,
 source_library_id BIGINT NOT NULL,
 PRIMARY KEY(document_id,source_library_id),
 FOREIGN KEY(document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE
);
CREATE TABLE document_provenance_source (
 document_id BIGINT NOT NULL,
 source_document_id BIGINT NOT NULL,
 source_library_id BIGINT NOT NULL,
 source_version BIGINT NOT NULL,
 dependency_kind VARCHAR(16) NOT NULL,
 PRIMARY KEY(document_id,source_document_id,dependency_kind),
 FOREIGN KEY(document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE
);
