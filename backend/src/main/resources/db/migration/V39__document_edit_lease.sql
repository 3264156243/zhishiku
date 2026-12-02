CREATE TABLE document_edit_lease (
 document_id BIGINT PRIMARY KEY,
 holder_id BIGINT NULL,
 holder_auth_version BIGINT NULL,
 token_hash CHAR(64) NULL,
 fence BIGINT NOT NULL DEFAULT 0,
 expires_at TIMESTAMP(6) NULL,
 FOREIGN KEY(document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE,
 FOREIGN KEY(holder_id) REFERENCES app_user(id) ON DELETE SET NULL
);
