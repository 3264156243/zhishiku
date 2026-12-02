CREATE TABLE note_restore_request (
    note_id BIGINT NOT NULL,
    request_key CHAR(36) NOT NULL,
    current_version BIGINT NOT NULL,
    target_version BIGINT NOT NULL,
    result_version BIGINT NOT NULL,
    PRIMARY KEY (note_id, request_key),
    FOREIGN KEY (note_id) REFERENCES personal_note(id) ON DELETE CASCADE
);
