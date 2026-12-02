CREATE TABLE evaluation_answer_review (
 run_id BIGINT NOT NULL,
 position_no INT NOT NULL,
 turn_id BIGINT NULL,
 version_no BIGINT NOT NULL DEFAULT 0,
 answer_grade VARCHAR(16) NULL,
 grounding_grade VARCHAR(16) NULL,
 refusal_correct BOOLEAN NULL,
 citation_grades TEXT NULL,
 review_note VARCHAR(500) NULL,
 attached_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 reviewed_at TIMESTAMP(6) NULL,
 PRIMARY KEY(run_id,position_no),
 FOREIGN KEY(run_id,position_no) REFERENCES evaluation_retrieval_result(run_id,position_no) ON DELETE CASCADE,
 FOREIGN KEY(turn_id) REFERENCES conversation_turn(id) ON DELETE SET NULL
);
