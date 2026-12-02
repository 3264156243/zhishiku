CREATE TABLE note_writing_source (
    note_id BIGINT NOT NULL,
    library_id BIGINT NOT NULL,
    document_id BIGINT NOT NULL,
    document_version BIGINT NOT NULL,
    PRIMARY KEY (note_id, library_id, document_id, document_version),
    INDEX ix_note_writing_source_document (document_id),
    FOREIGN KEY (note_id) REFERENCES personal_note(id) ON DELETE CASCADE
);
