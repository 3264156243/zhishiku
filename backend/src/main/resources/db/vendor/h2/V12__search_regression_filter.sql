-- H2 is the authorization and publication regression substitute. Native Chinese ranking is verified on MySQL.
CREATE INDEX idx_h2_search_publication ON knowledge_document(status,parse_state,library_id);
