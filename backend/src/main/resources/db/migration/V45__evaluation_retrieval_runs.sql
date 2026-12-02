CREATE TABLE evaluation_run (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 set_id BIGINT NOT NULL,
 snapshot BIGINT NOT NULL CHECK(snapshot>0),
 actor_id BIGINT NOT NULL,
 request_key CHAR(36) NOT NULL,
 status VARCHAR(12) NOT NULL DEFAULT 'RUNNING' CHECK(status IN ('RUNNING','COMPLETE','CANCELLED')),
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 finished_at TIMESTAMP(6) NULL,
 FOREIGN KEY(set_id,snapshot) REFERENCES evaluation_snapshot(set_id,version_no) ON DELETE CASCADE,
 FOREIGN KEY(actor_id) REFERENCES app_user(id) ON DELETE CASCADE,
 UNIQUE(set_id,snapshot,actor_id,request_key),
 INDEX idx_evaluation_run_actor(set_id,snapshot,actor_id,id)
);

CREATE TABLE evaluation_retrieval_result (
 run_id BIGINT NOT NULL,
 position_no INT NOT NULL CHECK(position_no BETWEEN 1 AND 100),
 outcome VARCHAR(24) NOT NULL CHECK(outcome IN ('SEARCHED','EVIDENCE_UNAVAILABLE','PERMISSION_PENDING','TIMEOUT')),
 engine VARCHAR(40) NULL,
 target_count INT NOT NULL DEFAULT 0,
 match_count INT NOT NULL DEFAULT 0,
 hits_json TEXT NOT NULL,
 duration_ms BIGINT NOT NULL,
 executed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(run_id,position_no),
 FOREIGN KEY(run_id) REFERENCES evaluation_run(id) ON DELETE CASCADE
);
