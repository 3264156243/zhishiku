CREATE TABLE library_folder (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    library_id BIGINT NOT NULL,
    parent_id BIGINT,
    name VARCHAR(100) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    FOREIGN KEY (library_id) REFERENCES knowledge_library(id),
    FOREIGN KEY (parent_id) REFERENCES library_folder(id),
    INDEX idx_folder_library (library_id)
);
CREATE TABLE library_tag (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    library_id BIGINT NOT NULL,
    name VARCHAR(50) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    FOREIGN KEY (library_id) REFERENCES knowledge_library(id),
    INDEX idx_tag_library (library_id)
);
ALTER TABLE knowledge_document ADD COLUMN folder_id BIGINT;
ALTER TABLE knowledge_document ADD FOREIGN KEY (folder_id) REFERENCES library_folder(id);
CREATE TABLE document_tag (
    document_id BIGINT NOT NULL,
    tag_id BIGINT NOT NULL,
    PRIMARY KEY (document_id,tag_id),
    FOREIGN KEY (document_id) REFERENCES knowledge_document(id),
    FOREIGN KEY (tag_id) REFERENCES library_tag(id)
);
CREATE TABLE upload_session (
    id VARCHAR(32) PRIMARY KEY,
    library_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    filename VARCHAR(255) NOT NULL,
    byte_size BIGINT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    chunk_size INT NOT NULL,
    chunk_count INT NOT NULL,
    state VARCHAR(20) NOT NULL DEFAULT 'OPEN',
    document_id BIGINT,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    expires_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (library_id) REFERENCES knowledge_library(id),
    FOREIGN KEY (actor_id) REFERENCES app_user(id),
    FOREIGN KEY (document_id) REFERENCES knowledge_document(id),
    INDEX idx_upload_actor (actor_id,state)
);
ALTER TABLE knowledge_library ADD COLUMN reserved_bytes BIGINT NOT NULL DEFAULT 0;
CREATE TABLE upload_chunk (
    session_id VARCHAR(32) NOT NULL,
    chunk_number INT NOT NULL,
    object_key VARCHAR(32) NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    byte_size BIGINT NOT NULL,
    PRIMARY KEY (session_id,chunk_number),
    FOREIGN KEY (session_id) REFERENCES upload_session(id)
);
