CREATE TABLE embedding_target_generation (
    id VARCHAR(36) PRIMARY KEY,
    document_id BIGINT NOT NULL,
    library_id BIGINT NOT NULL,
    target_version BIGINT NOT NULL,
    content_revision BIGINT NOT NULL,
    document_version BIGINT NOT NULL,
    provider VARCHAR(64) NOT NULL,
    model VARCHAR(120) NOT NULL,
    dimensions INT NOT NULL,
    profile_sha256 VARCHAR(64) NOT NULL,
    plan_sha256 VARCHAR(64) NOT NULL,
    total_chunks INT NOT NULL,
    completed_chunks INT NOT NULL DEFAULT 0,
    state VARCHAR(16) NOT NULL DEFAULT 'BUILDING',
    version BIGINT NOT NULL DEFAULT 0,
    created_by VARCHAR(100) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uq_target_generation_document UNIQUE (id,document_id),
    CONSTRAINT fk_target_generation_document FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE,
    CONSTRAINT fk_target_generation_library FOREIGN KEY (library_id,target_version) REFERENCES embedding_migration_target(library_id,version_no),
    CONSTRAINT ck_target_generation_dimensions CHECK (dimensions BETWEEN 128 AND 4096),
    CONSTRAINT ck_target_generation_progress CHECK (completed_chunks>=0 AND completed_chunks<=total_chunks AND total_chunks BETWEEN 1 AND 512),
    CONSTRAINT ck_target_generation_state CHECK (state IN ('BUILDING','READY'))
);
CREATE INDEX idx_target_generation_document ON embedding_target_generation(document_id);
CREATE TABLE embedding_target_chunk (
    generation_id VARCHAR(36) NOT NULL,
    document_id BIGINT NOT NULL,
    chunk_number INT NOT NULL,
    segment_index INT NOT NULL,
    start_offset INT NOT NULL,
    end_offset INT NOT NULL,
    embedding VARBINARY(16384) NOT NULL,
    PRIMARY KEY (generation_id,chunk_number),
    CONSTRAINT fk_target_chunk_generation FOREIGN KEY (generation_id,document_id) REFERENCES embedding_target_generation(id,document_id) ON DELETE CASCADE
);
CREATE INDEX idx_target_chunk_document ON embedding_target_chunk(document_id);
