-- Nullable capabilities preserve legacy role grants, including fixture/import inserts.
ALTER TABLE library_member ADD COLUMN can_edit BOOLEAN NULL;
ALTER TABLE library_member ADD COLUMN can_review BOOLEAN NULL;
ALTER TABLE library_member ADD COLUMN can_publish BOOLEAN NULL;
ALTER TABLE library_member ADD COLUMN can_manage BOOLEAN NULL;
ALTER TABLE knowledge_library ADD COLUMN publish_mode VARCHAR(32) NOT NULL DEFAULT 'INDEPENDENT_REVIEW';
ALTER TABLE knowledge_library ADD CONSTRAINT ck_library_publish_mode CHECK (publish_mode IN ('INDEPENDENT_REVIEW','DIRECT_PUBLISH'));
