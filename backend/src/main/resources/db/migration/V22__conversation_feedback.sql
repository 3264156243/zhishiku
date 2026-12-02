CREATE TABLE conversation_feedback (
 turn_id BIGINT PRIMARY KEY,
 version BIGINT NOT NULL,
 state VARCHAR(16) NOT NULL,
 rating VARCHAR(16),
 issue VARCHAR(24),
 comment TEXT NOT NULL,
 updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(turn_id) REFERENCES conversation_turn(id) ON DELETE CASCADE
);
CREATE TABLE conversation_feedback_revision (
 turn_id BIGINT NOT NULL,
 version BIGINT NOT NULL,
 state VARCHAR(16) NOT NULL,
 rating VARCHAR(16),
 issue VARCHAR(24),
 comment TEXT NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(turn_id,version),
 FOREIGN KEY(turn_id) REFERENCES conversation_turn(id) ON DELETE CASCADE
);
