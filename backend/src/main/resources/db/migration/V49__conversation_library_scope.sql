ALTER TABLE knowledge_conversation MODIFY COLUMN library_id BIGINT NULL;
ALTER TABLE knowledge_conversation ADD COLUMN scope_json VARCHAR(4096) NULL;
ALTER TABLE conversation_turn ADD COLUMN answer_scope_json TEXT NULL;
ALTER TABLE conversation_turn ADD COLUMN model_citations_json VARCHAR(512) NULL;
ALTER TABLE managed_answer_provider ADD COLUMN library_ids_json VARCHAR(4096) NULL;
