-- Old metadata history never captured classification. Preserve that fact rather than
-- assigning today's taxonomy to past entries. IDs deliberately have no taxonomy FK.
ALTER TABLE document_metadata_history
    ADD COLUMN before_classification_captured BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE document_metadata_history ADD COLUMN before_folder_id BIGINT NULL;
ALTER TABLE document_metadata_history ADD COLUMN before_folder_path VARCHAR(2048) NULL;
ALTER TABLE document_metadata_history ADD COLUMN before_tags_json LONGTEXT NULL;
ALTER TABLE document_metadata_history ADD COLUMN after_classification_captured BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE document_metadata_history ADD COLUMN after_folder_id BIGINT NULL;
ALTER TABLE document_metadata_history ADD COLUMN after_folder_path VARCHAR(2048) NULL;
ALTER TABLE document_metadata_history ADD COLUMN after_tags_json LONGTEXT NULL;
