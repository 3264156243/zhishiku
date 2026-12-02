ALTER TABLE knowledge_library ADD COLUMN state VARCHAR(16) NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE knowledge_library ADD COLUMN quota_bytes BIGINT NOT NULL DEFAULT 104857600;
ALTER TABLE knowledge_library ADD COLUMN used_bytes BIGINT NOT NULL DEFAULT 0;
ALTER TABLE knowledge_library ADD COLUMN deleted_at TIMESTAMP(6) NULL;
ALTER TABLE knowledge_library ADD COLUMN state_before_delete VARCHAR(16) NOT NULL DEFAULT 'ACTIVE';
UPDATE knowledge_library l SET used_bytes=(SELECT COALESCE(SUM(d.byte_size),0) FROM knowledge_document d WHERE d.library_id=l.id);
UPDATE knowledge_library SET quota_bytes=used_bytes WHERE used_bytes>quota_bytes;
ALTER TABLE library_member ADD COLUMN can_download BOOLEAN NOT NULL DEFAULT FALSE;
UPDATE library_member SET can_download=TRUE WHERE member_role='OWNER';
ALTER TABLE knowledge_document ADD COLUMN restricted BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE knowledge_document ADD COLUMN deleted_at TIMESTAMP(6) NULL;
CREATE TABLE document_acl (
    document_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    PRIMARY KEY (document_id,user_id),
    FOREIGN KEY (document_id) REFERENCES knowledge_document(id),
    FOREIGN KEY (user_id) REFERENCES app_user(id)
);
