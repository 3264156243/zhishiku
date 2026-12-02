package cn.zhixu.knowledge.content;

/** Document restrictions composed with the caller's library, lifecycle and capability checks. */
public final class DocumentAccessSql {
  private DocumentAccessSql() {}

  public static String allowed(String document, String user) {
    return documentAcl(document, user) + " AND " + DocumentProvenanceSql.allowed(document, user);
  }

  // Fixed internal SQL expressions only. Source checks use this predicate without recursion.
  static String documentAcl(String document, String user) {
    return """
        (%1$s.restricted=FALSE OR EXISTS (
          SELECT 1 FROM document_acl read_acl WHERE read_acl.document_id=%1$s.id
          AND read_acl.user_id=%2$s))
        """
        .formatted(document, user);
  }
}
