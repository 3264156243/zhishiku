CREATE TABLE evaluation_permission_trial (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 run_id BIGINT NOT NULL,
 position_no INT NOT NULL,
 tester_id BIGINT NOT NULL,
 document_id BIGINT NULL,
 document_version BIGINT NULL,
 status VARCHAR(24) NOT NULL DEFAULT 'PENDING'
   CHECK(status IN ('PENDING','PROTECTED','UNEXPECTED_RESULT','CONFIG_CHANGED','WITHDRAWN')),
 issued_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 completed_at TIMESTAMP(6) NULL,
 UNIQUE(run_id,position_no),
 FOREIGN KEY(run_id,position_no) REFERENCES evaluation_retrieval_result(run_id,position_no) ON DELETE CASCADE,
 FOREIGN KEY(tester_id) REFERENCES app_user(id),
 INDEX idx_permission_trial_inbox(tester_id,status,id),
 CHECK((document_id IS NULL AND document_version IS NULL)
    OR (document_id IS NOT NULL AND document_version IS NOT NULL))
);
