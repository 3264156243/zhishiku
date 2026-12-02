-- Independent ledger transactions must not wait on parent rows locked by the conversation.
-- Numeric scope snapshots survive conversation deletion and contain no enterprise content.
CREATE TABLE model_account_quota (
 user_id BIGINT PRIMARY KEY,
 version BIGINT NOT NULL DEFAULT 0,
 monthly_tokens BIGINT NULL,
 max_concurrent INT NULL,
 updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 CHECK (version>=0),
 CHECK (monthly_tokens IS NULL OR monthly_tokens BETWEEN 1 AND 1000000000000),
 CHECK (max_concurrent IS NULL OR max_concurrent BETWEEN 1 AND 20)
);
CREATE TABLE model_call (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 request_id CHAR(36) NOT NULL UNIQUE,
 conversation_id BIGINT NOT NULL,
 request_key CHAR(36) NOT NULL,
 user_id BIGINT NOT NULL,
 library_id BIGINT NOT NULL,
 task_type VARCHAR(24) NOT NULL,
 engine_id VARCHAR(80) NOT NULL,
 simulated BOOLEAN NOT NULL,
 state VARCHAR(16) NOT NULL,
 input_tokens BIGINT NULL,
 output_tokens BIGINT NULL,
 provider_request_id VARCHAR(200) NULL,
 provider_receipt_hash CHAR(64) NULL UNIQUE,
 prompt_revision BIGINT NULL,
 configuration_revision BIGINT NULL,
 budget_month CHAR(7) NOT NULL,
 reserved_tokens BIGINT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 finished_at TIMESTAMP(6) NULL,
 UNIQUE (conversation_id,request_key),
 INDEX idx_model_call_user (user_id,id),
 INDEX idx_model_call_library (library_id,id),
 INDEX idx_model_call_created (created_at,id),
 INDEX idx_model_call_budget (user_id,budget_month),
 CHECK (state IN ('PENDING','SUCCEEDED','FAILED')),
 CHECK (task_type='ANSWER'),
 CHECK (input_tokens IS NULL OR input_tokens>=0),
 CHECK (output_tokens IS NULL OR output_tokens>=0),
 CHECK ((input_tokens IS NULL AND output_tokens IS NULL AND provider_request_id IS NULL AND provider_receipt_hash IS NULL)
     OR (input_tokens IS NOT NULL AND output_tokens IS NOT NULL AND provider_request_id IS NOT NULL AND provider_receipt_hash IS NOT NULL)),
 CHECK (simulated=FALSE OR input_tokens IS NULL),
 CHECK (reserved_tokens IS NULL OR reserved_tokens>0),
 CHECK (simulated=FALSE OR reserved_tokens IS NULL),
 CHECK ((state='PENDING' AND finished_at IS NULL AND input_tokens IS NULL)
     OR (state IN ('SUCCEEDED','FAILED') AND finished_at IS NOT NULL))
);
