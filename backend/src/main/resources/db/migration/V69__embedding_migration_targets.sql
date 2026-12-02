CREATE TABLE embedding_migration_target (
    library_id BIGINT NOT NULL,
    version_no BIGINT NOT NULL,
    model VARCHAR(120) NOT NULL,
    dimensions INT NOT NULL,
    created_by VARCHAR(100) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (library_id,version_no),
    CONSTRAINT fk_embedding_target_library FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE
);
