package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.organization.DepartmentAncestrySql;

/** Bind the same account ID twice. Direct grants take precedence over departments/groups. */
public final class LibraryMembershipSql {
  private LibraryMembershipSql() {}

  private static final String INDIRECT_GRANTS =
      """
      SELECT department_grant.library_id,department_user.id AS user_id,
        (department_grant.member_role='EDITOR') AS can_edit,department_grant.can_download
      FROM library_department_grant department_grant JOIN app_user department_user
        ON department_user.department_id=department_grant.department_id
      UNION ALL
      SELECT department_grant.library_id,department_user.id AS user_id,
        (department_grant.member_role='EDITOR') AS can_edit,department_grant.can_download
      FROM library_department_grant department_grant
      JOIN %s path ON path.ancestor_id=department_grant.department_id
      JOIN app_user department_user ON department_user.department_id=path.descendant_id
      WHERE department_grant.include_descendants=TRUE
      UNION ALL
      SELECT library_id,applicant_id AS user_id,granted_edit AS can_edit,granted_download AS can_download
      FROM library_access_request WHERE state='APPROVED' AND expires_at>CURRENT_TIMESTAMP(6)
      UNION ALL
      """
              .formatted(DepartmentAncestrySql.RELATION)
          + UserGroupSql.INDIRECT_GRANTS;

  private static String approved(String library, String user, String capability) {
    return "EXISTS (SELECT 1 FROM library_access_request temporary_grant JOIN app_user"
        + " temporary_user ON temporary_user.id=temporary_grant.applicant_id WHERE"
        + " temporary_grant.library_id="
        + library
        + " AND temporary_grant.applicant_id="
        + user
        + " AND temporary_grant.state='APPROVED' AND"
        + " temporary_grant.expires_at>CURRENT_TIMESTAMP(6) AND temporary_user.enabled=TRUE AND"
        + " temporary_user.must_change_password=FALSE AND temporary_grant.granted_"
        + capability
        + "=TRUE)";
  }

  public static final String FOR_USER =
      """
      (SELECT direct_member.library_id,direct_member.user_id,direct_member.member_role,
        (direct_member.can_download OR %s) AS can_download,
        (direct_member.member_role='OWNER' OR COALESCE(direct_member.can_edit,direct_member.member_role IN ('EDITOR','REVIEWER')) OR %s) AS can_edit,
        (direct_member.member_role='OWNER' OR COALESCE(direct_member.can_review,direct_member.member_role='REVIEWER')) AS can_review,
        (direct_member.member_role='OWNER' OR COALESCE(direct_member.can_publish,FALSE)) AS can_publish,
        (direct_member.member_role='OWNER' OR COALESCE(direct_member.can_manage,FALSE)) AS can_manage
      FROM library_member direct_member JOIN app_user direct_user ON direct_user.id=direct_member.user_id
      JOIN knowledge_library direct_library ON direct_library.id=direct_member.library_id
      WHERE direct_member.user_id=? AND direct_user.enabled=TRUE AND direct_user.must_change_password=FALSE
        AND (direct_library.library_type<>'PERSONAL' OR direct_library.owner_id=direct_user.id)
      UNION ALL
      SELECT shared_library.id AS library_id,sharing_user.id,
        CASE WHEN MAX(CASE WHEN indirect.can_edit=TRUE THEN 1 ELSE 0 END)>0 THEN 'EDITOR' ELSE 'READER' END AS member_role,
        (MAX(CASE WHEN indirect.can_download=TRUE THEN 1 ELSE 0 END)>0) AS can_download,
        (MAX(CASE WHEN indirect.can_edit=TRUE THEN 1 ELSE 0 END)>0) AS can_edit,FALSE,FALSE,FALSE
      FROM app_user sharing_user CROSS JOIN knowledge_library shared_library
      LEFT JOIN (%s) indirect ON indirect.user_id=sharing_user.id AND indirect.library_id=shared_library.id
      WHERE sharing_user.enabled=TRUE AND sharing_user.must_change_password=FALSE AND sharing_user.id=?
        AND shared_library.library_type<>'PERSONAL'
        AND (shared_library.enterprise_visible=TRUE OR indirect.library_id IS NOT NULL)
        AND NOT EXISTS (SELECT 1 FROM library_member direct_grant WHERE direct_grant.library_id=shared_library.id AND direct_grant.user_id=sharing_user.id)
      GROUP BY shared_library.id,sharing_user.id)
      """
          .formatted(
              approved("direct_member.library_id", "direct_member.user_id", "download"),
              approved("direct_member.library_id", "direct_member.user_id", "edit"),
              INDIRECT_GRANTS);

  // Fixed internal expressions only. The same READ sources protect derived provenance.
  public static String exists(String library, String user) {
    return """
    (EXISTS (SELECT 1 FROM library_member member_grant JOIN app_user member_user ON member_user.id=member_grant.user_id
       JOIN knowledge_library member_library ON member_library.id=member_grant.library_id
       WHERE member_grant.library_id=%s AND member_grant.user_id=%s AND member_user.enabled=TRUE AND member_user.must_change_password=FALSE
         AND (member_library.library_type<>'PERSONAL' OR member_library.owner_id=member_user.id))
     OR EXISTS (SELECT 1 FROM app_user sharing_user JOIN (%s) source_grant ON source_grant.user_id=sharing_user.id
       JOIN knowledge_library source_library ON source_library.id=source_grant.library_id
       WHERE sharing_user.enabled=TRUE AND sharing_user.must_change_password=FALSE
         AND source_library.library_type<>'PERSONAL'
         AND source_grant.library_id=%s AND sharing_user.id=%s)
     OR EXISTS (SELECT 1 FROM knowledge_library enterprise_library CROSS JOIN app_user enterprise_user
        WHERE enterprise_user.id=%s AND enterprise_library.id=%s AND enterprise_library.enterprise_visible=TRUE
          AND enterprise_user.enabled=TRUE AND enterprise_user.must_change_password=FALSE))
    """
        .formatted(library, user, INDIRECT_GRANTS, library, user, user, library);
  }
}
