ALTER TABLE knowledge_library ADD COLUMN library_type VARCHAR(16) NOT NULL DEFAULT 'LEGACY';
ALTER TABLE knowledge_library ADD CONSTRAINT ck_library_type CHECK (library_type IN ('LEGACY','PERSONAL'));
