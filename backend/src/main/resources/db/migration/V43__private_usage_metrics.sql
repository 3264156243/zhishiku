CREATE TABLE usage_collection_state (
 id INT PRIMARY KEY CHECK(id=1),
 started_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
INSERT INTO usage_collection_state(id) VALUES (1);
CREATE TABLE usage_metric (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 library_id BIGINT NOT NULL,
 actor_id BIGINT NOT NULL,
 kind VARCHAR(12) NOT NULL CHECK(kind IN ('SEARCH','QUESTION')),
 zero_result BOOLEAN NOT NULL DEFAULT FALSE,
 with_evidence BOOLEAN NOT NULL DEFAULT FALSE,
 turn_id BIGINT NULL UNIQUE,
 telemetry_key CHAR(36) NULL,
 occurred_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE,
 FOREIGN KEY(actor_id) REFERENCES app_user(id) ON DELETE CASCADE,
 FOREIGN KEY(turn_id) REFERENCES conversation_turn(id) ON DELETE CASCADE,
 CONSTRAINT ck_usage_turn CHECK ((kind='SEARCH' AND turn_id IS NULL AND with_evidence=FALSE) OR (kind='QUESTION' AND turn_id IS NOT NULL)),
 INDEX idx_usage_library_time(library_id,occurred_at,kind),
 INDEX idx_usage_actor_time(actor_id,occurred_at),
 UNIQUE(actor_id,library_id,telemetry_key)
);
