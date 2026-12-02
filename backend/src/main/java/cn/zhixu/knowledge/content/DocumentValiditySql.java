package cn.zhixu.knowledge.content;

/** Shared temporal policy. Every placeholder must receive the same UTC query snapshot. */
public final class DocumentValiditySql {
  private DocumentValiditySql() {}

  public static final int MAX_REPLACEMENT_DEPTH = 64;
  public static final String CTE = cte("");

  public static String forDocument() {
    return cte(" AND root_document.id=?");
  }

  /** Limits replacement traversal to writing dependencies on this owner's notes. */
  public static String forWritingNotes() {
    return cte(
        " AND EXISTS (SELECT 1 FROM note_writing_source ws JOIN personal_note pn ON"
            + " pn.id=ws.note_id WHERE ws.document_id=root_document.id AND pn.owner_id=?)");
  }

  public static String forLibraries(int count) {
    if (count < 1)
      throw new IllegalArgumentException("At least one authorized library is required");
    return cte(
        " AND root_document.library_id IN ("
            + String.join(",", java.util.Collections.nCopies(count, "?"))
            + ")");
  }

  private static String cte(String rootPredicate) {
    return """
    WITH RECURSIVE replacement_walk(root_id,successor_id,depth) AS (
      SELECT m.document_id,m.replacement_document_id,1 FROM document_metadata m
      JOIN knowledge_document root_document ON root_document.id=m.document_id
      JOIN knowledge_document next_document ON next_document.id=m.replacement_document_id
        AND next_document.library_id=root_document.library_id
      WHERE m.replacement_document_id IS NOT NULL %s
      UNION ALL
      SELECT w.root_id,m.replacement_document_id,w.depth+1
      FROM replacement_walk w JOIN document_metadata m ON m.document_id=w.successor_id
      JOIN knowledge_document current_document ON current_document.id=w.successor_id
      JOIN knowledge_document next_document ON next_document.id=m.replacement_document_id
        AND next_document.library_id=current_document.library_id
      WHERE m.replacement_document_id IS NOT NULL AND w.depth<64
    )
    """
        .formatted(rootPredicate);
  }

  /**
   * Two occurrences of nowSql, effective start then exclusive expiry. Aliases are code constants.
   */
  public static String superseded(String documentAlias, String nowSql) {
    return "EXISTS (SELECT 1 FROM replacement_walk rw"
        + " JOIN knowledge_document successor ON successor.id=rw.successor_id"
        + " LEFT JOIN document_metadata successor_meta ON successor_meta.document_id=successor.id"
        + " WHERE rw.root_id="
        + documentAlias
        + ".id"
        + " AND successor.library_id="
        + documentAlias
        + ".library_id"
        + " AND successor.status='PUBLISHED' AND successor.parse_state='READY'"
        + " AND successor.deleted_at IS NULL"
        + " AND (successor_meta.effective_from IS NULL OR successor_meta.effective_from<="
        + nowSql
        + ")"
        + " AND (successor_meta.expires_at IS NULL OR successor_meta.expires_at>"
        + nowSql
        + "))";
  }

  /** Four occurrences of nowSql: own start/expiry, then downstream start/expiry. */
  public static String active(String documentAlias, String metadataAlias, String nowSql) {
    return "("
        + metadataAlias
        + ".effective_from IS NULL OR "
        + metadataAlias
        + ".effective_from<="
        + nowSql
        + ")"
        + " AND ("
        + metadataAlias
        + ".expires_at IS NULL OR "
        + metadataAlias
        + ".expires_at>"
        + nowSql
        + ")"
        + " AND NOT ("
        + superseded(documentAlias, nowSql)
        + ")";
  }
}
