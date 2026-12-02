ALTER TABLE knowledge_document ADD COLUMN revision_keep_count INT NOT NULL DEFAULT 100;
ALTER TABLE document_revision ADD COLUMN purged_at TIMESTAMP(6);
CREATE TABLE storage_snapshot_guard (id INT PRIMARY KEY);
INSERT INTO storage_snapshot_guard(id) VALUES (1);
