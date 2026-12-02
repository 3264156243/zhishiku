CREATE TABLE document_metadata_history (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id BIGINT NOT NULL,
    kind VARCHAR(32) NOT NULL,
    actor_user_id BIGINT NULL,
    actor_name VARCHAR(120) NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    before_title VARCHAR(200) NULL,
    before_source VARCHAR(512) NULL,
    before_attribution VARCHAR(120) NULL,
    before_effective_from DATETIME(6) NULL,
    before_expires_at DATETIME(6) NULL,
    before_replacement_document_id BIGINT NULL,
    before_document_version BIGINT NULL,
    after_title VARCHAR(200) NOT NULL,
    after_source VARCHAR(512) NOT NULL,
    after_attribution VARCHAR(120) NOT NULL,
    after_effective_from DATETIME(6) NULL,
    after_expires_at DATETIME(6) NULL,
    after_replacement_document_id BIGINT NULL,
    after_document_version BIGINT NOT NULL,
    FOREIGN KEY(document_id) REFERENCES knowledge_document(id),
    INDEX idx_metadata_history_document(document_id,id)
);
-- This is an observed upgrade baseline, not a reconstruction of prior changes or actors.
-- Replacement IDs intentionally have no FK: they are historical values, dynamically redacted.
INSERT INTO document_metadata_history(
    document_id,kind,actor_user_id,actor_name,
    after_title,after_source,after_attribution,after_effective_from,
    after_expires_at,after_replacement_document_id,after_document_version)
SELECT d.id,'UPGRADE_BASELINE',NULL,NULL,d.title,COALESCE(m.source,''),COALESCE(m.attribution,''),
       m.effective_from,m.expires_at,m.replacement_document_id,d.version
FROM knowledge_document d LEFT JOIN document_metadata m ON m.document_id=d.id;
