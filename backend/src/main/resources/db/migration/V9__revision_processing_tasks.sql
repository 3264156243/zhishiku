ALTER TABLE document_revision ADD COLUMN parse_state VARCHAR(20) NOT NULL DEFAULT 'READY';
ALTER TABLE document_task RENAME TO document_task_v5;
CREATE TABLE document_task (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id BIGINT NOT NULL,
    revision_number BIGINT NOT NULL DEFAULT 0,
    actor_id BIGINT NOT NULL,
    format VARCHAR(12) NOT NULL,
    source_object_key VARCHAR(128),
    source_filename VARCHAR(255),
    state VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
    attempts INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 4,
    version BIGINT NOT NULL DEFAULT 0,
    lease_token VARCHAR(64),
    lease_until TIMESTAMP(6),
    next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    error_code VARCHAR(40),
    error_message VARCHAR(500),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (document_id,revision_number),
    FOREIGN KEY (document_id) REFERENCES knowledge_document(id),
    FOREIGN KEY (actor_id) REFERENCES app_user(id),
    INDEX idx_task_dispatch_v9 (state,next_attempt_at)
);
INSERT INTO document_task(id,document_id,revision_number,actor_id,format,source_object_key,source_filename,state,
    attempts,max_attempts,version,lease_token,lease_until,next_attempt_at,error_code,error_message,created_at,updated_at)
SELECT t.id,t.document_id,0,t.actor_id,t.format,
    COALESCE(r.object_key,d.object_key),COALESCE(r.filename,d.filename),t.state,t.attempts,t.max_attempts,
    t.version,t.lease_token,t.lease_until,t.next_attempt_at,t.error_code,t.error_message,t.created_at,t.updated_at
FROM document_task_v5 t JOIN knowledge_document d ON d.id=t.document_id
LEFT JOIN document_revision r ON r.document_id=d.id AND r.revision_number=1;
DROP TABLE document_task_v5;
