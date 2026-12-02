CREATE TABLE model_configuration (
 id INT PRIMARY KEY,
 version BIGINT NOT NULL DEFAULT 0,
 top_k INT NOT NULL,
 search_mode VARCHAR(16) NOT NULL,
 temperature DECIMAL(3,2) NOT NULL,
 context_budget INT NOT NULL,
 change_note VARCHAR(500) NOT NULL,
 published_revision BIGINT NULL,
 updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 CHECK (id=1),
 CHECK (top_k BETWEEN 1 AND 50),
 CHECK (context_budget BETWEEN 2048 AND 64000),
 CHECK (temperature BETWEEN 0 AND 2)
);
CREATE TABLE model_configuration_revision (
 revision BIGINT PRIMARY KEY,
 top_k INT NOT NULL,
 search_mode VARCHAR(16) NOT NULL,
 temperature DECIMAL(3,2) NOT NULL,
 context_budget INT NOT NULL,
 change_note VARCHAR(500) NOT NULL,
 engine_id VARCHAR(80) NOT NULL,
 index_profile VARCHAR(80) NOT NULL,
 fingerprint CHAR(64) NOT NULL,
 published_by VARCHAR(120) NOT NULL,
 published_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
ALTER TABLE model_configuration ADD CONSTRAINT fk_model_configuration_revision
 FOREIGN KEY(published_revision) REFERENCES model_configuration_revision(revision);
INSERT INTO model_configuration(id,top_k,search_mode,temperature,context_budget,change_note)
 VALUES (1,3,'fulltext',0,16000,'');
ALTER TABLE conversation_turn ADD COLUMN configuration_source VARCHAR(16) NULL;
ALTER TABLE conversation_turn ADD COLUMN configuration_revision BIGINT NULL;
ALTER TABLE conversation_turn ADD COLUMN configuration_fingerprint CHAR(64) NULL;
ALTER TABLE conversation_turn ADD COLUMN retrieval_top_k INT NULL;
ALTER TABLE conversation_turn ADD COLUMN retrieval_mode VARCHAR(16) NULL;
ALTER TABLE conversation_turn ADD COLUMN context_budget INT NULL;
