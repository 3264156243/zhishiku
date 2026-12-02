ALTER TABLE knowledge_document ADD COLUMN content_revision BIGINT NOT NULL DEFAULT 1;
CREATE TABLE document_revision (
    document_id BIGINT NOT NULL,
    revision_number BIGINT NOT NULL,
    creator_id BIGINT NOT NULL,
    filename VARCHAR(255) NOT NULL,
    content LONGTEXT NOT NULL,
    original_data LONGBLOB NOT NULL,
    object_key VARCHAR(128),
    media_type VARCHAR(100) NOT NULL,
    locations_json LONGTEXT,
    warnings_json LONGTEXT,
    sha256 VARCHAR(64) NOT NULL,
    byte_size BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    change_note VARCHAR(500) NOT NULL DEFAULT '',
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (document_id,revision_number),
    FOREIGN KEY (document_id) REFERENCES knowledge_document(id),
    FOREIGN KEY (creator_id) REFERENCES app_user(id)
);
INSERT INTO document_revision(document_id,revision_number,creator_id,filename,content,original_data,object_key,
    media_type,locations_json,warnings_json,sha256,byte_size,state)
SELECT id,1,author_id,filename,content,original_data,object_key,media_type,locations_json,warnings_json,sha256,byte_size,'PUBLISHED'
FROM knowledge_document WHERE status='PUBLISHED' AND parse_state='READY';
