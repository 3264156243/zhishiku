CREATE TABLE connector_run (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 library_id BIGINT NOT NULL,
 source_id VARCHAR(64) NOT NULL,
 actor VARCHAR(128) NOT NULL,
 outcome VARCHAR(16) NOT NULL,
 cursor_number BIGINT NULL,
 created_count INT NOT NULL,
 revised_count INT NOT NULL,
 deleted_count INT NOT NULL,
 skipped_count INT NOT NULL,
 failure_code VARCHAR(32) NULL,
 started_at TIMESTAMP(6) NOT NULL,
 finished_at TIMESTAMP(6) NOT NULL,
 FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE
);

CREATE INDEX ix_connector_run_history ON connector_run(library_id,source_id,id);
