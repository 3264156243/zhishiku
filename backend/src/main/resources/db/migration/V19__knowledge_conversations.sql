CREATE TABLE knowledge_conversation (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 owner_id BIGINT NOT NULL,
 library_id BIGINT NOT NULL,
 title VARCHAR(100) NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
 version BIGINT NOT NULL DEFAULT 0,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(owner_id) REFERENCES app_user(id) ON DELETE CASCADE,
 FOREIGN KEY(library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE,
 INDEX idx_conversation_owner(owner_id,updated_at)
);
CREATE TABLE conversation_turn (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 conversation_id BIGINT NOT NULL,
 request_key VARCHAR(36) NOT NULL,
 question VARCHAR(256) NOT NULL,
 answer TEXT NOT NULL,
 engine VARCHAR(40) NOT NULL,
 strategy VARCHAR(40) NOT NULL,
 evidence_json TEXT NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(conversation_id) REFERENCES knowledge_conversation(id) ON DELETE CASCADE,
 UNIQUE KEY uq_conversation_request(conversation_id,request_key)
);
