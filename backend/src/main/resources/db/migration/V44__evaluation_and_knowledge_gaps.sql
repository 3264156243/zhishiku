CREATE TABLE evaluation_set (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 library_id BIGINT NOT NULL,
 name VARCHAR(100) NOT NULL,
 draft_version BIGINT NOT NULL DEFAULT 0,
 latest_frozen BIGINT NOT NULL DEFAULT 0,
 FOREIGN KEY(library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE,
 INDEX idx_evaluation_set_library(library_id,id)
);

CREATE TABLE evaluation_snapshot (
 set_id BIGINT NOT NULL,
 version_no BIGINT NOT NULL,
 frozen_at TIMESTAMP(6) NULL,
 PRIMARY KEY(set_id,version_no),
 FOREIGN KEY(set_id) REFERENCES evaluation_set(id) ON DELETE CASCADE
);

CREATE TABLE evaluation_question (
 set_id BIGINT NOT NULL,
 version_no BIGINT NOT NULL,
 position_no INT NOT NULL CHECK(position_no BETWEEN 1 AND 100),
 question VARCHAR(256) NOT NULL,
 scenario VARCHAR(24) NOT NULL,
 expected_answer TEXT NOT NULL,
 evidence_json TEXT NOT NULL,
 PRIMARY KEY(set_id,version_no,position_no),
 FOREIGN KEY(set_id,version_no) REFERENCES evaluation_snapshot(set_id,version_no) ON DELETE CASCADE
);

CREATE TABLE knowledge_gap (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 library_id BIGINT NOT NULL,
 reporter_id BIGINT NOT NULL,
 request_key CHAR(36) NOT NULL,
 summary VARCHAR(100) NOT NULL,
 description TEXT NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'OPEN' CHECK(status IN ('OPEN','RESOLVED','DISMISSED','WITHDRAWN')),
 decision VARCHAR(500) NULL,
 version BIGINT NOT NULL DEFAULT 0,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE(library_id,reporter_id,request_key),
 FOREIGN KEY(library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE,
 FOREIGN KEY(reporter_id) REFERENCES app_user(id) ON DELETE CASCADE,
 INDEX idx_knowledge_gap_inbox(library_id,status,id),
 INDEX idx_knowledge_gap_reporter(library_id,reporter_id,id)
);
