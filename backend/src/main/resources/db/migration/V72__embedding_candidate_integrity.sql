ALTER TABLE embedding_target_generation ADD COLUMN integrity_sha256 VARCHAR(64);
ALTER TABLE embedding_target_generation ADD COLUMN applied_build_id VARCHAR(36);
ALTER TABLE embedding_target_generation ADD COLUMN applied_at TIMESTAMP(6);
