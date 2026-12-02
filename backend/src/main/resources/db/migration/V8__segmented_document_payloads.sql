CREATE TABLE document_text_chunk (
    document_id BIGINT NOT NULL,
    content_kind VARCHAR(12) NOT NULL,
    chunk_number INT NOT NULL,
    content LONGTEXT NOT NULL,
    search_text LONGTEXT,
    PRIMARY KEY (document_id,content_kind,chunk_number),
    FOREIGN KEY (document_id) REFERENCES knowledge_document(id)
);
CREATE TABLE revision_text_chunk (
    document_id BIGINT NOT NULL,
    revision_number BIGINT NOT NULL,
    content_kind VARCHAR(12) NOT NULL,
    chunk_number INT NOT NULL,
    content LONGTEXT NOT NULL,
    search_text LONGTEXT,
    PRIMARY KEY (document_id,revision_number,content_kind,chunk_number),
    FOREIGN KEY (document_id,revision_number) REFERENCES document_revision(document_id,revision_number)
);
