package cn.zhixu.knowledge.organization;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.identity.PasswordRules;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrganizationImportService {
  public static final int MAX_BYTES = 262144;

  public record RowResult(int row, List<String> errors) {}

  public record Result(
      String digest,
      int total,
      int ready,
      int failed,
      int imported,
      boolean committed,
      List<RowResult> rows) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final OrganizationService organization;
  private final AuditService audit;

  public OrganizationImportService(
      JdbcTemplate jdbc,
      AccountService accounts,
      OrganizationService organization,
      AuditService audit) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.organization = organization;
    this.audit = audit;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result process(
      String actor, String kind, byte[] bytes, boolean commit, String expectedDigest) {
    accounts.requireAdmin(actor);
    boolean members = kind.equals("members");
    if (!members && !kind.equals("departments")) throw new ApiException(400, "不支持的导入类型");
    var input = parse(bytes);
    var header = members ? List.of("账号", "姓名", "部门编码", "初始密码") : List.of("部门编码", "部门名称", "上级部门编码");
    if (!input.getFirst().equals(header)) throw new ApiException(400, "表头与模板不一致，请使用对应模板");
    if (input.size() < 2 || input.size() > 101) throw new ApiException(400, "每次请导入1至100条记录");
    String digest;
    try {
      digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
    if (commit && !digest.equals(expectedDigest)) throw new ApiException(409, "文件已变化，请重新校验");
    // Department edits, account creation and import share this lock and transaction.
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
    accounts.requireAdmin(actor);
    var existing = organization.list(actor);
    Map<String, Long> departments = new HashMap<>();
    for (var department : existing) departments.put(key(department.code()), department.id());
    Set<String> usernames =
        new HashSet<>(jdbc.query("SELECT LOWER(username) FROM app_user", (r, i) -> r.getString(1)));
    var records = input.subList(1, input.size());
    Map<String, Integer> frequencies = new HashMap<>();
    for (var row : records)
      if (!row.isEmpty()) frequencies.merge(key(row.getFirst()), 1, Integer::sum);
    Map<String, String> parents = new HashMap<>();
    if (!members)
      for (var row : records) if (row.size() == 3) parents.put(key(row.get(0)), key(row.get(2)));
    List<RowResult> results = new ArrayList<>();
    for (int index = 0; index < records.size(); index++) {
      var row = records.get(index);
      List<String> errors = new ArrayList<>();
      if (row.size() != header.size()) errors.add("列数与模板不一致");
      else {
        String code = row.get(0).strip();
        if (!code.matches(members ? "[A-Za-z0-9_.-]{3,64}" : "[A-Za-z0-9_-]{1,32}"))
          errors.add(members ? "账号需3至64位字母、数字或_.-" : "部门编码格式无效");
        if (frequencies.getOrDefault(key(code), 0) > 1)
          errors.add(members ? "文件内账号重复" : "文件内部门编码重复");
        if (members ? usernames.contains(key(code)) : departments.containsKey(key(code)))
          errors.add(members ? "账号已存在，不会覆盖" : "部门编码已存在，不会覆盖");
        String name = row.get(1).strip();
        if (name.isEmpty()
            || name.codePointCount(0, name.length()) > 100
            || name.codePoints().anyMatch(Character::isISOControl))
          errors.add("名称需1至100个字符且不含控制字符");
        String parent = key(row.get(2));
        if (members) {
          if (parent.isEmpty() || !departments.containsKey(parent)) errors.add("部门编码不存在");
          try {
            PasswordRules.validate(row.get(3));
          } catch (ApiException invalid) {
            errors.add(invalid.getMessage());
          }
          if (row.get(3).codePoints().anyMatch(Character::isISOControl)) errors.add("初始密码不能包含控制字符");
        } else {
          if (!parent.isEmpty() && !departments.containsKey(parent) && !parents.containsKey(parent))
            errors.add("上级部门编码不存在");
          Set<String> visited = new HashSet<>();
          String cursor = key(code);
          while (!cursor.isEmpty() && parents.containsKey(cursor)) {
            if (!visited.add(cursor)) {
              errors.add("部门关系形成循环");
              break;
            }
            cursor = parents.get(cursor);
          }
        }
      }
      results.add(new RowResult(index + 2, List.copyOf(errors)));
    }
    int failed = (int) results.stream().filter(row -> !row.errors().isEmpty()).count();
    if (!commit || failed > 0)
      return new Result(digest, records.size(), records.size() - failed, failed, 0, false, results);
    if (members) {
      for (var row : records) {
        String username = row.getFirst().strip();
        accounts.create(actor, username, row.get(1), row.get(3), departments.get(key(row.get(2))));
        jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", username);
      }
    } else {
      var remaining = new ArrayList<>(records);
      while (!remaining.isEmpty()) {
        int oldSize = remaining.size();
        for (var iterator = remaining.iterator(); iterator.hasNext(); ) {
          var row = iterator.next();
          String parent = key(row.get(2));
          if (!parent.isEmpty() && !departments.containsKey(parent)) continue;
          organization.save(
              actor, null, row.get(0).strip(), row.get(1), departments.get(parent), 0);
          departments.put(
              key(row.get(0)),
              jdbc.queryForObject(
                  "SELECT id FROM department WHERE LOWER(code)=?", Long.class, key(row.get(0))));
          iterator.remove();
        }
        if (remaining.size() == oldSize) throw new ApiException(409, "部门关系已变化，请重新校验");
      }
    }
    audit.record(
        actor,
        members ? "ORGANIZATION_MEMBERS_IMPORTED" : "ORGANIZATION_DEPARTMENTS_IMPORTED",
        "IMPORT_COUNT",
        records.size());
    accounts.requireAdmin(actor);
    return new Result(digest, records.size(), records.size(), 0, records.size(), true, results);
  }

  private static String key(String value) {
    return value.strip().toLowerCase(Locale.ROOT);
  }

  // Strict, bounded CSV. Quoted commas, escaped quotes and CRLF are supported.
  // No uploaded cell or parser fragment is included in error responses.
  private static List<List<String>> parse(byte[] bytes) {
    if (bytes.length == 0 || bytes.length > MAX_BYTES)
      throw new ApiException(400, "CSV大小需在1字节至256KiB之间");
    String text;
    try {
      text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    } catch (CharacterCodingException invalid) {
      throw new ApiException(400, "请使用UTF-8编码的CSV文件");
    }
    if (text.startsWith("\uFEFF")) text = text.substring(1);
    List<List<String>> rows = new ArrayList<>();
    List<String> row = new ArrayList<>();
    StringBuilder cell = new StringBuilder();
    boolean quoted = false, closed = false, started = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (quoted) {
        if (c == '"') {
          if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
            cell.append('"');
            i++;
          } else {
            quoted = false;
            closed = true;
          }
        } else cell.append(c);
      } else if (c == ',' || c == '\r' || c == '\n') {
        row.add(cell.toString());
        cell.setLength(0);
        started = false;
        closed = false;
        if (row.size() > 4) throw new ApiException(400, "CSV列数超出模板范围");
        if (c != ',') {
          rows.add(List.copyOf(row));
          row.clear();
          if (rows.size() > 101) throw new ApiException(400, "每次最多导入100条记录");
          if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
        }
      } else if (c == '"' && !started && !closed) {
        quoted = true;
        started = true;
      } else {
        if (closed || c == '"') throw new ApiException(400, "CSV引号格式无效，请使用模板重新导出");
        cell.append(c);
        started = true;
      }
    }
    if (quoted) throw new ApiException(400, "CSV引号未闭合");
    if (started || closed || !row.isEmpty()) {
      row.add(cell.toString());
      rows.add(List.copyOf(row));
    }
    if (rows.isEmpty()) throw new ApiException(400, "CSV内容为空");
    return rows;
  }
}
