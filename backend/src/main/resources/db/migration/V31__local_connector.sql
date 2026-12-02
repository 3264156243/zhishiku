ALTER TABLE webhook_delivery MODIFY COLUMN document_id BIGINT NULL;

CREATE TABLE connector_cursor (
 library_id BIGINT PRIMARY KEY,
 source_id VARCHAR(64) NOT NULL,
 cursor_number BIGINT NOT NULL,
 batch_digest CHAR(64) NOT NULL,
 created_count INT NOT NULL,
 revised_count INT NOT NULL,
 deleted_count INT NOT NULL,
 skipped_count INT NOT NULL,
 completed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE
);

CREATE TABLE connector_item (
 library_id BIGINT NOT NULL,
 source_item VARCHAR(64) NOT NULL,
 document_id BIGINT NULL,
 source_cursor BIGINT NOT NULL,
 source_hash CHAR(64) NULL,
 tombstone BOOLEAN NOT NULL DEFAULT FALSE,
 PRIMARY KEY (library_id,source_item),
 FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE,
 FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE SET NULL
);
