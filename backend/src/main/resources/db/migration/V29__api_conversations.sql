CREATE TABLE api_conversation (
 credential_id CHAR(32) NOT NULL,
 request_key CHAR(36) NOT NULL,
 conversation_id BIGINT NULL,
 library_id BIGINT NOT NULL,
 title_hash CHAR(64) NOT NULL,
 PRIMARY KEY(credential_id,request_key),
 UNIQUE KEY uq_api_conversation_id(conversation_id),
 FOREIGN KEY(credential_id) REFERENCES api_credential(id) ON DELETE CASCADE,
 FOREIGN KEY(conversation_id) REFERENCES knowledge_conversation(id) ON DELETE SET NULL
);
