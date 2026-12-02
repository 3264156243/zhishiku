CREATE TABLE app_user (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 username VARCHAR(64) NOT NULL UNIQUE,
 password_hash VARCHAR(100) NOT NULL,
 display_name VARCHAR(100) NOT NULL,
 system_role VARCHAR(16) NOT NULL,
 enabled BOOLEAN NOT NULL DEFAULT TRUE,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
CREATE TABLE knowledge_library (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 name VARCHAR(100) NOT NULL,
 description VARCHAR(1000) NOT NULL,
 owner_id BIGINT NOT NULL,
 version BIGINT NOT NULL DEFAULT 0,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY (owner_id) REFERENCES app_user(id)
);
CREATE TABLE library_member (
 library_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 member_role VARCHAR(16) NOT NULL,
 PRIMARY KEY (library_id,user_id),
 FOREIGN KEY (library_id) REFERENCES knowledge_library(id),
 FOREIGN KEY (user_id) REFERENCES app_user(id)
);
CREATE TABLE knowledge_document (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 library_id BIGINT NOT NULL,
 author_id BIGINT NOT NULL,
 title VARCHAR(200) NOT NULL,
 filename VARCHAR(255) NOT NULL,
 content LONGTEXT NOT NULL,
 original_data LONGBLOB NOT NULL,
 sha256 VARCHAR(64) NOT NULL,
 byte_size BIGINT NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
 version BIGINT NOT NULL DEFAULT 0,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY (library_id) REFERENCES knowledge_library(id),
 FOREIGN KEY (author_id) REFERENCES app_user(id),
 UNIQUE (library_id,sha256),
 INDEX idx_document_library_status (library_id,status)
);
CREATE TABLE personal_note (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 owner_id BIGINT NOT NULL,
 title VARCHAR(200) NOT NULL,
 content LONGTEXT NOT NULL,
 version BIGINT NOT NULL DEFAULT 0,
 updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY (owner_id) REFERENCES app_user(id)
);
CREATE TABLE audit_event (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 actor VARCHAR(64) NOT NULL,
 action VARCHAR(64) NOT NULL,
 resource_type VARCHAR(32) NOT NULL,
 resource_id VARCHAR(64) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 INDEX idx_audit_created (created_at)
);
