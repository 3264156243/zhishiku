CREATE TABLE document_embedding_chunk (
    document_id BIGINT NOT NULL,
    chunk_number INT NOT NULL,
    content_revision BIGINT NOT NULL,
    segment_index INT NOT NULL,
    start_offset INT NOT NULL,
    end_offset INT NOT NULL,
    embedding VARBINARY(4096) NOT NULL,
    PRIMARY KEY (document_id, chunk_number),
    FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE
);