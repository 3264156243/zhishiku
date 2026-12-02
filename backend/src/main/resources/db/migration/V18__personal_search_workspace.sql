CREATE TABLE personal_search_history (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  query_text VARCHAR(256) NOT NULL,
  search_mode VARCHAR(16) NOT NULL,
  library_id BIGINT NULL,
  query_digest CHAR(64) NOT NULL,
  searched_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  FOREIGN KEY(user_id) REFERENCES app_user(id) ON DELETE CASCADE,
  UNIQUE KEY uq_personal_search(user_id,query_digest),
  INDEX idx_personal_search_recent(user_id,id)
);
-- Scope IDs are observations, not a permission grant. Removed libraries must not reveal captions.
CREATE TABLE personal_document_favorite (
  user_id BIGINT NOT NULL,
  document_id BIGINT NOT NULL,
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY(user_id,document_id),
  FOREIGN KEY(user_id) REFERENCES app_user(id) ON DELETE CASCADE,
  FOREIGN KEY(document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE
);
