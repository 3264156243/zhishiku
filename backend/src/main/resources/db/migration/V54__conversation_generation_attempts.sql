CREATE TABLE conversation_generation (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    conversation_id BIGINT NOT NULL,
    owner_id BIGINT NOT NULL,
    request_key CHAR(36) NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    state VARCHAR(24) NOT NULL,
    started_at TIMESTAMP(6) NOT NULL,
    deadline_at TIMESTAMP(6) NOT NULL,
    cancel_requested_at TIMESTAMP(6) NULL,
    finished_at TIMESTAMP(6) NULL,
    turn_id BIGINT NULL,
    reason VARCHAR(32) NULL,
    UNIQUE KEY uk_generation_request(conversation_id,request_key),
    INDEX idx_generation_owner(owner_id,conversation_id,id),
    FOREIGN KEY(conversation_id) REFERENCES knowledge_conversation(id) ON DELETE CASCADE,
    FOREIGN KEY(owner_id) REFERENCES app_user(id),
    FOREIGN KEY(turn_id) REFERENCES conversation_turn(id) ON DELETE SET NULL
);
