CREATE TABLE embedding_library_snapshot (
    id VARCHAR(36) PRIMARY KEY,
    library_id BIGINT NOT NULL,
    document_count INT NOT NULL,
    chunk_count INT NOT NULL,
    inventory_sha256 VARCHAR(64) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_embed_library_snapshot_library FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE,
    CONSTRAINT uq_embed_library_snapshot_inventory UNIQUE (library_id,inventory_sha256)
);
CREATE INDEX idx_embed_library_snapshot_created ON embedding_library_snapshot(library_id,created_at);

CREATE TABLE embedding_library_snapshot_member (
    library_snapshot_id VARCHAR(36) NOT NULL,
    snapshot_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (library_snapshot_id,snapshot_id),
    CONSTRAINT fk_embed_library_snapshot_header FOREIGN KEY (library_snapshot_id) REFERENCES embedding_library_snapshot(id) ON DELETE CASCADE,
    CONSTRAINT fk_embed_library_snapshot_member FOREIGN KEY (snapshot_id) REFERENCES embedding_index_snapshot(id) ON DELETE CASCADE
);
CREATE INDEX idx_embed_library_snapshot_member ON embedding_library_snapshot_member(snapshot_id);
