CREATE FULLTEXT INDEX idx_document_search_ngram ON document_search_chunk(search_text) WITH PARSER ngram;
