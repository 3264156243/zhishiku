ALTER TABLE conversation_turn ADD COLUMN matched_at_retrieval BIGINT NULL;
ALTER TABLE conversation_turn ADD COLUMN retry_of_turn_id BIGINT NULL;
CREATE INDEX idx_turn_retry ON conversation_turn(conversation_id,retry_of_turn_id);
