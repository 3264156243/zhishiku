CREATE TABLE managed_answer_provider (
 id INT PRIMARY KEY CHECK(id=1),
 version_no BIGINT NOT NULL DEFAULT 0,
 base_url VARCHAR(300) NULL,
 engine VARCHAR(40) NULL,
 library_id BIGINT NULL,
 encrypted_key VARCHAR(1024) NULL,
 enabled BOOLEAN NOT NULL DEFAULT FALSE,
 tested BOOLEAN NOT NULL DEFAULT FALSE,
 last_test_at TIMESTAMP(6) NULL
);
INSERT INTO managed_answer_provider(id) VALUES (1);
