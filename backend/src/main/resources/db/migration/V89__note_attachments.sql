ALTER TABLE personal_note ADD COLUMN attachment_version BIGINT NOT NULL DEFAULT 0;

CREATE TABLE personal_note_attachment (
    id BIGINT NOT NULL AUTO_INCREMENT,
    note_id BIGINT NOT NULL,
    document_id BIGINT NOT NULL,
    revision_number BIGINT NOT NULL,
    PRIMARY KEY (id),
    UNIQUE (note_id, document_id, revision_number),
    FOREIGN KEY (note_id) REFERENCES personal_note(id) ON DELETE CASCADE
);
