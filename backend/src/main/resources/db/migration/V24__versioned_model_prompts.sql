CREATE TABLE model_prompt_template (
 template_key VARCHAR(16) PRIMARY KEY,
 version BIGINT NOT NULL DEFAULT 0,
 system_prompt TEXT NOT NULL,
 business_prompt TEXT NOT NULL,
 change_note VARCHAR(500) NOT NULL DEFAULT '',
 published_revision BIGINT NULL,
 updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
CREATE TABLE model_prompt_revision (
 template_key VARCHAR(16) NOT NULL,
 revision BIGINT NOT NULL,
 system_prompt TEXT NOT NULL,
 business_prompt TEXT NOT NULL,
 change_note VARCHAR(500) NOT NULL,
 fingerprint CHAR(64) NOT NULL,
 published_by VARCHAR(120) NOT NULL,
 published_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(template_key,revision),
 FOREIGN KEY(template_key) REFERENCES model_prompt_template(template_key)
);
ALTER TABLE model_prompt_template ADD CONSTRAINT fk_prompt_published_revision
 FOREIGN KEY(template_key,published_revision) REFERENCES model_prompt_revision(template_key,revision);
INSERT INTO model_prompt_template(template_key,system_prompt,business_prompt) VALUES ('QA','',''),('WRITING','','');
ALTER TABLE conversation_turn ADD COLUMN prompt_source VARCHAR(16) NULL;
ALTER TABLE conversation_turn ADD COLUMN prompt_revision BIGINT NULL;
ALTER TABLE conversation_turn ADD COLUMN prompt_fingerprint CHAR(64) NULL;
