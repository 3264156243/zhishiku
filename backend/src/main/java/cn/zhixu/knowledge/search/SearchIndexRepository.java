package cn.zhixu.knowledge.search;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Current published content only. Each source parameter remains bounded by the existing text
 * chunks.
 */
@Repository
public class SearchIndexRepository {
  private final JdbcTemplate jdbc;
  private final cn.zhixu.knowledge.content.ContentRepository content;

  private final EmbeddingJobRequests embeddingJobs;

  public SearchIndexRepository(
      JdbcTemplate jdbc,
      cn.zhixu.knowledge.content.ContentRepository content,
      EmbeddingJobRequests embeddingJobs) {
    this.jdbc = jdbc;
    this.content = content;
    this.embeddingJobs = embeddingJobs;
  }

  @org.springframework.transaction.annotation.Transactional(
      isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void rebuild(long document) {
    var libraries =
        jdbc.queryForList(
            "SELECT library_id FROM knowledge_document WHERE id=?", Long.class, document);
    if (libraries.isEmpty()) return;
    // Serialize delayed rebuilds with recycling/restoration. The persistent deleted_at marker wins.
    content.lock(libraries.getFirst());
    replace("d.id=?", document);
    embeddingJobs.onRebuild(libraries.getFirst(), document);
  }

  @org.springframework.transaction.annotation.Transactional(
      isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void rebuildLibrary(long library) {
    content.lock(library);
    replace("d.library_id=?", library);
    embeddingJobs.onRebuild(library, null);
  }

  private void replace(String target, long id) {
    jdbc.update(
        "DELETE FROM document_search_chunk WHERE document_id IN (SELECT d.id FROM"
            + " knowledge_document d WHERE "
            + target
            + ")",
        id);
    String eligible =
        target
            + " AND d.status='PUBLISHED' AND d.parse_state='READY' AND d.deleted_at IS NULL AND"
            + " l.state<>'DELETED' AND NOT EXISTS(SELECT 1 FROM document_purge p WHERE"
            + " p.document_id=d.id)";
    jdbc.update(
        "INSERT INTO document_search_chunk(document_id,chunk_number,search_text) SELECT"
            + " d.id,0,d.title FROM knowledge_document d JOIN knowledge_library l ON"
            + " l.id=d.library_id WHERE "
            + eligible,
        id);
    jdbc.update(
        "INSERT INTO document_search_chunk(document_id,chunk_number,search_text) SELECT"
            + " d.id,1,d.content FROM knowledge_document d JOIN knowledge_library l ON"
            + " l.id=d.library_id WHERE "
            + eligible
            + " AND d.content<>''",
        id);
    jdbc.update(
        "INSERT INTO document_search_chunk(document_id,chunk_number,search_text) SELECT"
            + " d.id,c.chunk_number+1,c.search_text FROM knowledge_document d JOIN"
            + " document_text_chunk c ON c.document_id=d.id AND c.content_kind='BODY' JOIN"
            + " knowledge_library l ON l.id=d.library_id WHERE "
            + eligible,
        id);
  }
}
