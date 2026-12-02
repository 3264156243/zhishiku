ALTER TABLE app_user ADD COLUMN audit_version BIGINT NOT NULL DEFAULT 0;
CREATE TABLE account_audit_scope (
    user_id BIGINT NOT NULL,
    library_id BIGINT NOT NULL,
    PRIMARY KEY (user_id, library_id),
    CONSTRAINT fk_audit_scope_user FOREIGN KEY (user_id) REFERENCES app_user(id) ON DELETE CASCADE,
    CONSTRAINT fk_audit_scope_library FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE
);
CREATE INDEX idx_audit_scope_library ON account_audit_scope(library_id,user_id);
