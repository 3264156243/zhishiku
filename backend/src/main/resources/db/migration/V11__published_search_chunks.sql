CREATE TABLE document_search_chunk (
    document_id BIGINT NOT NULL,
    chunk_number INT NOT NULL,
    search_text LONGTEXT NOT NULL,
    PRIMARY KEY(document_id,chunk_number),
    FOREIGN KEY(document_id) REFERENCES knowledge_document(id)
);
INSERT INTO document_search_chunk(document_id,chunk_number,search_text)
SELECT id,0,title FROM knowledge_document WHERE status='PUBLISHED' AND parse_state='READY';
INSERT INTO document_search_chunk(document_id,chunk_number,search_text)
SELECT id,1,content FROM knowledge_document WHERE status='PUBLISHED' AND parse_state='READY' AND content<>'';
INSERT INTO document_search_chunk(document_id,chunk_number,search_text)
SELECT d.id,c.chunk_number+1,c.search_text
FROM knowledge_document d JOIN document_text_chunk c ON c.document_id=d.id AND c.content_kind='BODY'
WHERE d.status='PUBLISHED' AND d.parse_state='READY';
