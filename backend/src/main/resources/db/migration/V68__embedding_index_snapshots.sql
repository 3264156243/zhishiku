CREATE TABLE embedding_index_snapshot (
    id VARCHAR(36) PRIMARY KEY,
    document_id BIGINT NOT NULL,
    source_build_id VARCHAR(36) NOT NULL,
    document_version BIGINT NOT NULL,
    content_revision BIGINT NOT NULL,
    model VARCHAR(120) NOT NULL,
    dimensions INT NOT NULL,
    chunk_count INT NOT NULL,
    chunk_algorithm VARCHAR(100) NOT NULL,
    chunk_max_code_points INT NOT NULL,
    chunk_min_boundary_code_points INT NOT NULL,
    integrity_sha256 VARCHAR(64) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_embedding_snapshot_document FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE,
    CONSTRAINT uq_embedding_snapshot_source UNIQUE (document_id,source_build_id)
);
CREATE INDEX idx_embedding_snapshot_document ON embedding_index_snapshot(document_id,created_at);
CREATE TABLE embedding_snapshot_chunk (
    document_id BIGINT NOT NULL,
    snapshot_id VARCHAR(36) NOT NULL,
    chunk_number INT NOT NULL,
    segment_index INT NOT NULL,
    start_offset INT NOT NULL,
    end_offset INT NOT NULL,
    embedding VARBINARY(4096) NOT NULL,
    PRIMARY KEY (snapshot_id,chunk_number),
    CONSTRAINT fk_embedding_snapshot_chunk FOREIGN KEY (snapshot_id) REFERENCES embedding_index_snapshot(id) ON DELETE CASCADE,
    CONSTRAINT fk_embedding_snapshot_chunk_document FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE
);
CREATE INDEX idx_embedding_snapshot_chunk_document ON embedding_snapshot_chunk(document_id);
