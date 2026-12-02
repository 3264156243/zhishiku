ALTER TABLE embedding_job ADD COLUMN plan_hash VARCHAR(64);
ALTER TABLE embedding_job ADD COLUMN total_chunks INT NOT NULL DEFAULT 0;
ALTER TABLE embedding_job ADD COLUMN completed_chunks INT NOT NULL DEFAULT 0;
CREATE TABLE embedding_job_stage (
    document_id BIGINT NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    chunk_number INT NOT NULL,
    embedding VARBINARY(4096) NOT NULL,
    PRIMARY KEY (document_id, chunk_number),
    CONSTRAINT fk_embedding_stage_job FOREIGN KEY (document_id) REFERENCES embedding_job(document_id) ON DELETE CASCADE
);
