CREATE TABLE directory_sync_cursor (
    id INT PRIMARY KEY,
    cursor_value BIGINT NOT NULL
);
INSERT INTO directory_sync_cursor(id,cursor_value) VALUES (1,0);

CREATE TABLE directory_sync_run (
    id CHAR(36) PRIMARY KEY,
    from_cursor BIGINT NOT NULL,
    to_cursor BIGINT NOT NULL,
    expected_people INT NOT NULL,
    received_people INT NOT NULL DEFAULT 0,
    next_page INT NOT NULL DEFAULT 0,
    state VARCHAR(16) NOT NULL,
    applied_people INT NOT NULL DEFAULT 0,
    skipped_people INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);

CREATE TABLE directory_sync_stage (
    run_id CHAR(36) NOT NULL,
    external_id VARCHAR(64) NOT NULL,
    change_json TEXT NOT NULL,
    PRIMARY KEY(run_id,external_id),
    FOREIGN KEY(run_id) REFERENCES directory_sync_run(id) ON DELETE CASCADE
);

CREATE TABLE directory_identity (
    external_id VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL UNIQUE,
    source_revision BIGINT NOT NULL,
    event_hash CHAR(64) NOT NULL,
    FOREIGN KEY(user_id) REFERENCES app_user(id)
);
