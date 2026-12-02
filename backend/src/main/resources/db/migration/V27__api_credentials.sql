CREATE TABLE api_credential (
 id CHAR(32) PRIMARY KEY,
 user_id BIGINT NOT NULL,
 name VARCHAR(100) NOT NULL,
 secret_hash CHAR(64) NOT NULL,
 account_version BIGINT NOT NULL,
 version BIGINT NOT NULL DEFAULT 0,
 created_at TIMESTAMP(6) NOT NULL,
 expires_at TIMESTAMP(6) NOT NULL,
 revoked_at TIMESTAMP(6) NULL,
 last_used_at TIMESTAMP(6) NULL,
 rate_minute BIGINT NOT NULL DEFAULT 0,
 rate_count INT NOT NULL DEFAULT 0,
 FOREIGN KEY(user_id) REFERENCES app_user(id) ON DELETE CASCADE,
 INDEX idx_api_credential_user(user_id,created_at)
);
CREATE TABLE api_credential_scope (
 credential_id CHAR(32) NOT NULL,
 scope VARCHAR(32) NOT NULL,
 PRIMARY KEY(credential_id,scope),
 FOREIGN KEY(credential_id) REFERENCES api_credential(id) ON DELETE CASCADE
);
CREATE TABLE api_credential_library (
 credential_id CHAR(32) NOT NULL,
 library_id BIGINT NOT NULL,
 PRIMARY KEY(credential_id,library_id),
 FOREIGN KEY(credential_id) REFERENCES api_credential(id) ON DELETE CASCADE,
 FOREIGN KEY(library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE
);
