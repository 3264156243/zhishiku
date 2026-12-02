CREATE TABLE webhook_subscription (
 library_id BIGINT PRIMARY KEY,
 enabled BOOLEAN NOT NULL,
 version BIGINT NOT NULL,
 target_fingerprint CHAR(64) NOT NULL,
 authorizing_user_id BIGINT NOT NULL,
 account_version BIGINT NOT NULL,
 FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE
);

CREATE TABLE webhook_delivery (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 event_id CHAR(36) NOT NULL UNIQUE,
 library_id BIGINT NOT NULL,
 document_id BIGINT NOT NULL,
 subscription_version BIGINT NOT NULL,
 event_type VARCHAR(40) NOT NULL,
 occurred_at TIMESTAMP(6) NOT NULL,
 state VARCHAR(16) NOT NULL,
 attempts INT NOT NULL DEFAULT 0,
 total_attempts INT NOT NULL DEFAULT 0,
 manual_retries INT NOT NULL DEFAULT 0,
 next_attempt_at TIMESTAMP(6) NOT NULL,
 lease_token CHAR(36) NULL,
 lease_until TIMESTAMP(6) NULL,
 last_http_status INT NULL,
 FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE,
 INDEX idx_webhook_due (state,next_attempt_at,id),
 INDEX idx_webhook_lease (state,lease_until,id),
 INDEX idx_webhook_library (library_id,id)
);
