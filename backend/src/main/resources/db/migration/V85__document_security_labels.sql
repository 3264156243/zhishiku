-- Labels are management metadata only. Existing access predicates are unchanged.
-- NULL means not classified; do not invent classifications or old historical values.
ALTER TABLE document_metadata ADD COLUMN security_level VARCHAR(24) NULL;
ALTER TABLE document_metadata ADD CONSTRAINT chk_document_security_level
    CHECK (security_level IS NULL OR security_level IN ('INTERNAL','SENSITIVE','CONFIDENTIAL'));
ALTER TABLE document_metadata_history ADD COLUMN before_security_level_captured BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE document_metadata_history ADD COLUMN before_security_level VARCHAR(24) NULL;
ALTER TABLE document_metadata_history ADD COLUMN after_security_level_captured BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE document_metadata_history ADD COLUMN after_security_level VARCHAR(24) NULL;
