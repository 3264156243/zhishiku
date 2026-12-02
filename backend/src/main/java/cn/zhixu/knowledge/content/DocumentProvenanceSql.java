package cn.zhixu.knowledge.content;

/** Flattened source dependencies apply to every version of a contributed document. */
public final class DocumentProvenanceSql {
  private DocumentProvenanceSql() {}

  /** One credential ID parameter. Flattened dependencies must also be in the grant. */
  public static String withinCredential(String document) {
    return "NOT EXISTS (SELECT 1 FROM document_provenance_library api_pl WHERE api_pl.document_id="
        + document
        + ".id AND NOT EXISTS (SELECT 1 FROM api_credential_library api_cl WHERE "
        + "api_cl.credential_id=? AND api_cl.library_id=api_pl.source_library_id))";
  }

  public static String allowed(String document, String user) {
    return """
    NOT EXISTS (
      SELECT 1 FROM document_provenance_library pl
      LEFT JOIN knowledge_library sl ON sl.id=pl.source_library_id
      WHERE pl.document_id=%s.id AND (sl.id IS NULL OR sl.state='DELETED' OR NOT %s)
    ) AND NOT EXISTS (
      SELECT 1 FROM document_provenance_source ps
      LEFT JOIN knowledge_document sd ON sd.id=ps.source_document_id
      LEFT JOIN knowledge_library sl ON sl.id=sd.library_id
      LEFT JOIN document_metadata sx ON sx.document_id=sd.id
      WHERE ps.document_id=%s.id AND (
        sd.id IS NULL OR sd.library_id<>ps.source_library_id OR sd.version<>ps.source_version
        OR (ps.dependency_kind='REQUIRED' AND (
          sl.state='DELETED' OR NOT %s
          OR sd.deleted_at IS NOT NULL
          OR sd.status<>'PUBLISHED' OR sd.parse_state<>'READY'
          OR NOT %s
          OR (sx.effective_from IS NOT NULL AND sx.effective_from>CURRENT_TIMESTAMP(6))
          OR (sx.expires_at IS NOT NULL AND sx.expires_at<=CURRENT_TIMESTAMP(6))
        ))
        OR (ps.dependency_kind='SUCCESSOR' AND sd.deleted_at IS NULL
          AND sd.status='PUBLISHED' AND sd.parse_state='READY'
          AND (sx.effective_from IS NULL OR sx.effective_from<=CURRENT_TIMESTAMP(6))
          AND (sx.expires_at IS NULL OR sx.expires_at>CURRENT_TIMESTAMP(6)))
      )
    )
    """
        .formatted(
            document,
            LibraryMembershipSql.exists("sl.id", user),
            document,
            LibraryMembershipSql.exists("sl.id", user),
            DocumentAccessSql.documentAcl("sd", user));
  }
}
