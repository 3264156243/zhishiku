package cn.zhixu.knowledge.organization;

/** A live ancestor relation shared by authorization and organization changes. */
public final class DepartmentAncestrySql {
  private DepartmentAncestrySql() {}

  public static final String RELATION =
      """
      (WITH RECURSIVE ancestry_path(descendant_id,ancestor_id) AS (
        SELECT id,parent_id FROM department WHERE parent_id IS NOT NULL
        UNION DISTINCT
        SELECT path.descendant_id,d.parent_id
        FROM ancestry_path path JOIN department d ON d.id=path.ancestor_id
        WHERE d.parent_id IS NOT NULL
      )
      SELECT descendant_id,ancestor_id FROM ancestry_path)
      """;
}
