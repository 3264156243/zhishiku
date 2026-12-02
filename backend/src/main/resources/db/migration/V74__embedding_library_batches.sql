CREATE TABLE embedding_library_batch (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    library_id BIGINT NOT NULL,
    target_version BIGINT NOT NULL,
    actor VARCHAR(100) NOT NULL,
    document_count INT NOT NULL,
    chunk_count INT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_embedding_batch_library FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE
);
CREATE INDEX idx_embedding_batch_history ON embedding_library_batch(library_id,id);
ALTER TABLE embedding_target_job ADD COLUMN batch_id BIGINT;
ALTER TABLE embedding_target_job ADD CONSTRAINT fk_target_job_batch FOREIGN KEY (batch_id) REFERENCES embedding_library_batch(id) ON DELETE SET NULL;
CREATE INDEX idx_target_job_batch ON embedding_target_job(batch_id);
