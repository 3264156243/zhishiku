CREATE TABLE note_writing_call (
    user_id BIGINT NOT NULL,
    request_id VARCHAR(36) NOT NULL,
    call_id VARCHAR(36) NOT NULL,
    note_id BIGINT NOT NULL,
    operation VARCHAR(16) NOT NULL,
    engine_id VARCHAR(80) NOT NULL,
    budget_month CHAR(7) NOT NULL,
    simulated BOOLEAN NOT NULL,
    state VARCHAR(16) NOT NULL,
    input_tokens BIGINT,
    output_tokens BIGINT,
    started_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    lease_until TIMESTAMP(6) NOT NULL,
    finished_at TIMESTAMP(6),
    PRIMARY KEY (user_id, request_id),
    UNIQUE (call_id),
    INDEX ix_note_writing_call_month (user_id, budget_month),
    INDEX ix_note_writing_call_pending (user_id, state, lease_until)
);

CREATE TABLE note_writing_application (
    note_id BIGINT NOT NULL,
    candidate_id VARCHAR(36) NOT NULL,
    result_version BIGINT NOT NULL,
    PRIMARY KEY (note_id, candidate_id),
    FOREIGN KEY (note_id) REFERENCES personal_note(id) ON DELETE CASCADE
);
