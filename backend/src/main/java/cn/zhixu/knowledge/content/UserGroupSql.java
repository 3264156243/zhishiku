package cn.zhixu.knowledge.content;

/** Fixed internal SQL aliases only; every fragment has zero parameter bindings. */
public final class UserGroupSql {
  private UserGroupSql() {}

  public static String eligible(String group, String user) {
    String department =
        "EXISTS (SELECT 1 FROM user_group_department ugd WHERE ugd.group_id="
            + group
            + ".id AND ugd.department_id="
            + user
            + ".department_id)";
    String account =
        "EXISTS (SELECT 1 FROM user_group_account uga WHERE uga.group_id="
            + group
            + ".id AND uga.user_id="
            + user
            + ".id)";
    String anyDepartment =
        "EXISTS (SELECT 1 FROM user_group_department ugd_any WHERE ugd_any.group_id="
            + group
            + ".id)";
    String anyAccount =
        "EXISTS (SELECT 1 FROM user_group_account uga_any WHERE uga_any.group_id=" + group + ".id)";
    return "("
        + group
        + ".enabled=TRUE AND (("
        + group
        + ".group_type='STATIC' AND EXISTS (SELECT 1 FROM user_group_member ugm WHERE ugm.group_id="
        + group
        + ".id AND ugm.user_id="
        + user
        + ".id)) OR ("
        + group
        + ".group_type='DYNAMIC' AND (("
        + group
        + ".rule_operator='OR' AND ("
        + department
        + " OR "
        + account
        + ")) OR ("
        + group
        + ".rule_operator='AND' AND ("
        + anyDepartment
        + " OR "
        + anyAccount
        + ") AND (NOT "
        + anyDepartment
        + " OR "
        + department
        + ") AND (NOT "
        + anyAccount
        + " OR "
        + account
        + "))))))";
  }

  public static final String INDIRECT_GRANTS =
      "SELECT group_grant.library_id,group_user.id AS"
          + " user_id,group_grant.can_edit,group_grant.can_download FROM library_group_grant"
          + " group_grant JOIN user_group effective_group ON"
          + " effective_group.id=group_grant.group_id JOIN app_user group_user ON "
          + eligible("effective_group", "group_user")
          + " WHERE group_user.enabled=TRUE AND group_user.must_change_password=FALSE";
}
