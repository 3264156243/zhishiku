CREATE TABLE embedding_index_publication (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id BIGINT NOT NULL,
    build_id VARCHAR(36) NOT NULL UNIQUE,
    document_version BIGINT NOT NULL,
    content_revision BIGINT NOT NULL,
    model VARCHAR(120) NOT NULL,
    dimensions INT NOT NULL,
    chunk_count INT NOT NULL,
    chunk_algorithm VARCHAR(100) NOT NULL,
    chunk_max_code_points INT NOT NULL,
    chunk_min_boundary_code_points INT NOT NULL,
    published_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_embedding_publication_document FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE
);
CREATE INDEX idx_embedding_publication_document ON embedding_index_publication(document_id,id);
