CREATE TABLE document_comment (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 document_id BIGINT NOT NULL,
 author_id BIGINT NOT NULL,
 body VARCHAR(2000) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL,
 FOREIGN KEY (document_id) REFERENCES knowledge_document(id) ON DELETE CASCADE,
 FOREIGN KEY (author_id) REFERENCES app_user(id),
 INDEX ix_document_comment_page (document_id,id)
);

CREATE TABLE comment_mention (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 comment_id BIGINT NOT NULL,
 recipient_id BIGINT NOT NULL,
 created_at TIMESTAMP(6) NOT NULL,
 FOREIGN KEY (comment_id) REFERENCES document_comment(id) ON DELETE CASCADE,
 FOREIGN KEY (recipient_id) REFERENCES app_user(id),
 UNIQUE (comment_id,recipient_id),
 INDEX ix_comment_mention_inbox (recipient_id,id)
);
