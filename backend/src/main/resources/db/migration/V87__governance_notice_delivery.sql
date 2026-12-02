CREATE TABLE governance_notice_delivery (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 document_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 expires_at DATETIME(6) NOT NULL,
 stage VARCHAR(16) NOT NULL,
 delivered_at TIMESTAMP(6) NOT NULL,
 CONSTRAINT uk_governance_delivery UNIQUE(document_id,user_id,expires_at,stage),
 FOREIGN KEY(document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE,
 CHECK(stage IN ('DUE_SOON','EXPIRED'))
);
CREATE TABLE governance_delivery_cursor (
 id INTEGER PRIMARY KEY,
 last_library_id BIGINT NOT NULL DEFAULT 0,
 version BIGINT NOT NULL DEFAULT 0
);
INSERT INTO governance_delivery_cursor(id,last_library_id,version) VALUES (1,0,0);
-- Store identities and actual delivery times, never historical document-title snapshots.
