CREATE TABLE api_write_request (
 credential_id CHAR(32) NOT NULL,
 key_hash CHAR(64) NOT NULL,
 request_hash CHAR(64) NOT NULL,
 library_id BIGINT NOT NULL,
 document_id BIGINT NOT NULL,
 result_status VARCHAR(20) NOT NULL,
 result_parse_state VARCHAR(20) NOT NULL,
 result_version BIGINT NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(credential_id,key_hash),
 FOREIGN KEY(credential_id) REFERENCES api_credential(id) ON DELETE CASCADE
);
