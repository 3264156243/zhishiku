CREATE TABLE document_share (
 id CHAR(32) PRIMARY KEY,
 token_hash CHAR(64) NOT NULL UNIQUE,
 document_id BIGINT NOT NULL,
 creator_id BIGINT NOT NULL,
 recipient_id BIGINT NOT NULL,
 created_at TIMESTAMP(6) NOT NULL,
 expires_at TIMESTAMP(6) NOT NULL,
 revoked_at TIMESTAMP(6) NULL,
 FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE,
 FOREIGN KEY (creator_id) REFERENCES app_user(id),
 FOREIGN KEY (recipient_id) REFERENCES app_user(id),
 INDEX ix_document_share_recent (document_id,created_at,id)
);
