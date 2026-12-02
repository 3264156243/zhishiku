package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.organization.OrganizationImportService;
import cn.zhixu.knowledge.organization.OrganizationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class OrganizationImportTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired OrganizationImportService imports;
  @Autowired OrganizationService organization;
  @Autowired PasswordEncoder encoder;
  @Autowired ObjectMapper mapper;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  String prefix, admin, ordinary, code;
  long department;
  static final String SECRET = "Initial99!";
  static final String MEMBERS = "账号,姓名,部门编码,初始密码\r\n";
  static final String DEPARTMENTS = "部门编码,部门名称,上级部门编码\r\n";

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      var url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    prefix = "imp_" + UUID.randomUUID().toString().substring(0, 8);
    admin = prefix + "_admin";
    ordinary = prefix + "_ordinary";
    code = prefix + "_root";
    for (var name : List.of(admin, ordinary))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          name,
          name,
          name.equals(admin) ? "ADMIN" : "USER");
    organization.save(admin, null, code, "原部门", null, 0);
    department = jdbc.queryForObject("SELECT id FROM department WHERE code=?", Long.class, code);
  }

  @AfterEach
  void clean() {
    jdbc.update(
        "DELETE FROM password_history WHERE user_id IN (SELECT id FROM app_user WHERE username LIKE"
            + " ?)",
        prefix + "%");
    jdbc.update("DELETE FROM app_user WHERE username LIKE ?", prefix + "%");
    jdbc.update("UPDATE department SET parent_id=NULL WHERE code LIKE ?", prefix + "%");
    jdbc.update("DELETE FROM department WHERE code LIKE ?", prefix + "%");
    jdbc.update("DELETE FROM audit_event WHERE actor=?", admin);
  }

  byte[] csv(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  OrganizationImportService.Result preview(String kind, String value) {
    return imports.process(admin, kind, csv(value), false, null);
  }

  OrganizationImportService.Result commit(String kind, String value) {
    var checked = preview(kind, value);
    return imports.process(admin, kind, csv(value), true, checked.digest());
  }

  long created(String suffix) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM app_user WHERE username=?", Long.class, prefix + suffix);
  }

  @Test
  void departmentsResolveParentsInEitherOrderAndAuditAtomically() {
    var value =
        "\uFEFF"
            + DEPARTMENTS
            + prefix
            + "_child,子部门,"
            + prefix
            + "_parent\r\n"
            + prefix
            + "_parent,父部门,"
            + code
            + "\r\n";
    var checked = preview("departments", value);
    assertEquals(2, checked.ready());
    assertEquals(0, checked.imported());
    var result = commit("departments", value);
    assertEquals(2, result.imported());
    assertTrue(result.committed());
    var child =
        organization.list(admin).stream()
            .filter(d -> d.code().equals(prefix + "_child"))
            .findFirst()
            .orElseThrow();
    var parent =
        organization.list(admin).stream()
            .filter(d -> d.code().equals(prefix + "_parent"))
            .findFirst()
            .orElseThrow();
    assertEquals(parent.id(), child.parentId());
    assertEquals(department, parent.parentId());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND"
                + " action='ORGANIZATION_DEPARTMENTS_IMPORTED'",
            Integer.class,
            admin));
  }

  @Test
  void membersAreOrdinaryMustChangePasswordsAndNeverEchoSecrets() throws Exception {
    String value = MEMBERS + prefix + "_new,\"姓名,双引号\"\"示例\"," + code + "," + SECRET + "\r\n";
    var result = commit("members", value);
    assertEquals(1, result.imported());
    assertFalse(mapper.writeValueAsString(result).contains(SECRET));
    var row =
        jdbc.queryForMap(
            "SELECT password_hash,system_role,must_change_password,department_id,display_name FROM"
                + " app_user WHERE username=?",
            prefix + "_new");
    assertTrue(encoder.matches(SECRET, (String) row.get("password_hash")));
    assertEquals("USER", row.get("system_role"));
    assertEquals(Boolean.TRUE, row.get("must_change_password"));
    assertEquals(department, ((Number) row.get("department_id")).longValue());
    assertEquals("姓名,双引号\"示例", row.get("display_name"));
    assertFalse(
        jdbc.queryForList("SELECT * FROM audit_event WHERE actor=?", admin)
            .toString()
            .contains(SECRET));
  }

  @Test
  void invalidRowsDoNotCreateEvenValidMembersOrOverwriteExistingOnes() {
    String value =
        MEMBERS
            + ordinary
            + ",替换姓名,"
            + code
            + ","
            + SECRET
            + "\n"
            + prefix
            + "_new,合法成员,"
            + code
            + ","
            + SECRET
            + "\n"
            + prefix
            + "_bad,错误部门,missing,"
            + SECRET
            + "\n"
            + prefix
            + "_dup,重复一,"
            + code
            + ","
            + SECRET
            + "\n"
            + (prefix + "_dup").toUpperCase()
            + ",重复二,"
            + code
            + ","
            + SECRET
            + "\n";
    var result = commit("members", value);
    assertEquals(4, result.failed());
    assertEquals(0, result.imported());
    assertFalse(result.committed());
    assertEquals(0, created("_new"));
    assertEquals(
        ordinary,
        jdbc.queryForObject(
            "SELECT display_name FROM app_user WHERE username=?", String.class, ordinary));
    assertEquals("账号已存在，不会覆盖", result.rows().getFirst().errors().getFirst());
  }

  @Test
  void cyclicOrUnknownDepartmentsLeaveExistingTreeUntouched() {
    var result =
        commit(
            "departments",
            DEPARTMENTS
                + prefix
                + "_a,A,"
                + prefix
                + "_b\n"
                + prefix
                + "_b,B,"
                + prefix
                + "_a\n"
                + prefix
                + "_c,C,missing\n");
    assertEquals(3, result.failed());
    assertEquals(0, result.imported());
    assertEquals(
        1, organization.list(admin).stream().filter(d -> d.code().startsWith(prefix)).count());
    assertNull(
        organization.list(admin).stream()
            .filter(d -> d.id() == department)
            .findFirst()
            .orElseThrow()
            .parentId());
  }

  @Test
  void commitRechecksStateAndDigestAndReplayDoesNotDuplicate() {
    String value = MEMBERS + prefix + "_new,成员," + code + "," + SECRET + "\n";
    var checked = preview("members", value);
    assertEquals(
        409,
        assertThrows(
                ApiException.class,
                () -> imports.process(admin, "members", csv(value + "\n"), true, checked.digest()))
            .status);
    var first = imports.process(admin, "members", csv(value), true, checked.digest());
    assertEquals(1, first.imported());
    var again = imports.process(admin, "members", csv(value), true, checked.digest());
    assertEquals(1, again.failed());
    assertEquals(1, created("_new"));
  }

  @Test
  void auditFailureRollsBackEntireBatch() {
    doThrow(new IllegalStateException("simulated audit failure"))
        .when(audit)
        .record(eq(admin), eq("ORGANIZATION_MEMBERS_IMPORTED"), anyString(), any());
    String value = MEMBERS + prefix + "_new,成员," + code + "," + SECRET + "\n";
    var checked = preview("members", value);
    assertThrows(
        IllegalStateException.class,
        () -> imports.process(admin, "members", csv(value), true, checked.digest()));
    assertEquals(0, created("_new"));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='ACCOUNT_CREATED'",
            Integer.class,
            admin));
  }

  @Test
  void authenticationAdminAndCsrfAreEnforced() throws Exception {
    String route = "/api/admin/organization/import/members/preview";
    var file =
        new MockMultipartFile(
            "file",
            "members.csv",
            "text/csv",
            csv(MEMBERS + prefix + "_new,成员," + code + "," + SECRET));
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(multipart(route).file(file).with(user(admin)).session(session))
        .andExpect(status().isForbidden());
    mvc.perform(multipart(route).file(file).with(csrf()).with(user(ordinary)).session(session))
        .andExpect(status().isForbidden());
    mvc.perform(multipart(route).file(file).with(csrf()).with(user(admin)).session(session))
        .andExpect(status().isOk());
  }

  @Test
  void invalidEncodingQuotesHeadersLimitsAndPasswordsAreRejectedSafely() {
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () -> imports.process(admin, "members", new byte[] {(byte) 0xff}, false, null))
            .status);
    for (String value : List.of("账号,姓名,部门编码,初始密码,系统角色\nx", MEMBERS + "\"unclosed", MEMBERS))
      assertEquals(400, assertThrows(ApiException.class, () -> preview("members", value)).status);
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () -> imports.process(admin, "members", new byte[262145], false, null))
            .status);
    var many = new StringBuilder(MEMBERS);
    for (int i = 0; i < 101; i++)
      many.append(prefix)
          .append(i)
          .append(",成员,")
          .append(code)
          .append(',')
          .append(SECRET)
          .append('\n');
    assertEquals(
        400, assertThrows(ApiException.class, () -> preview("members", many.toString())).status);
    var bad = preview("members", MEMBERS + prefix + "_new,成员," + code + ",short\n");
    assertEquals(1, bad.failed());
    assertFalse(bad.rows().getFirst().errors().getFirst().contains("short"));
  }

  @Test
  void concurrentImportsCreateAtMostOneBatch() throws Exception {
    String value = MEMBERS + prefix + "_new,成员," + code + "," + SECRET + "\n";
    var checked = preview("members", value);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var futures =
          pool.invokeAll(
              List.of(
                  () -> imports.process(admin, "members", csv(value), true, checked.digest()),
                  () -> imports.process(admin, "members", csv(value), true, checked.digest())));
      int imported = 0;
      for (var future : futures)
        imported += ((OrganizationImportService.Result) future.get()).imported();
      assertEquals(1, imported);
      assertEquals(1, created("_new"));
    }
  }
}
