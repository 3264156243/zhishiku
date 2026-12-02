package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.model.ModelCallLedger;
import cn.zhixu.knowledge.notes.NoteWritingStatusService;
import java.math.BigInteger;
import java.time.Clock;
import java.time.YearMonth;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
    properties = {
      "spring.config.import=",
      "knowledge.bootstrap.password=",
      "knowledge.writing.enabled=false"
    })
@ActiveProfiles("test")
@AutoConfigureMockMvc
class NoteWritingStatusTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired Clock clock;
  @Autowired MockMvc mvc;
  @Autowired NoteWritingStatusService writing;

  @Test
  void adminOnlyStatusPartitionsCurrentMonthAndKeepsExactReportedTokens() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      var url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    String admin = "writing_status_admin_" + suffix;
    String employee = "writing_status_user_" + suffix;
    insertAccount(admin, "ADMIN");
    long employeeId = insertAccount(employee, "USER");
    try {
      var month = YearMonth.from(clock.instant().atZone(ModelCallLedger.BUDGET_ZONE));
      var before = writing.status(admin).usage();
      call(employeeId, month, "SUCCEEDED", true, 3600, 17L, 5L);
      call(employeeId, month, "FAILED", false, 3600, null, null);
      call(employeeId, month, "PENDING", false, 3600, null, null);
      call(employeeId, month, "PENDING", false, -3600, null, null);
      call(employeeId, month.minusMonths(1), "SUCCEEDED", true, 3600, 99L, 99L);

      var status = writing.status(admin);
      assertFalse(status.enabled());
      assertNull(status.model());
      var usage = status.usage();
      assertEquals(month.toString(), usage.month());
      assertEquals(before.started() + 4, usage.started());
      assertEquals(before.succeeded() + 1, usage.succeeded());
      assertEquals(before.failed() + 1, usage.failed());
      assertEquals(before.inProgress() + 1, usage.inProgress());
      assertEquals(before.expired() + 1, usage.expired());
      assertEquals(before.reported() + 1, usage.reported());
      assertEquals(before.simulated() + 1, usage.simulated());
      assertEquals(
          tokens(before.inputTokens()).add(BigInteger.valueOf(17)), tokens(usage.inputTokens()));
      assertEquals(
          tokens(before.outputTokens()).add(BigInteger.valueOf(5)), tokens(usage.outputTokens()));
      var uri = "/api/admin/writing-model/status";
      mvc.perform(get(uri)).andExpect(status().isUnauthorized());
      mvc.perform(get(uri).sessionAttr("accountVersion", 0L).with(user(employee)))
          .andExpect(status().isForbidden());
      mvc.perform(get(uri).sessionAttr("accountVersion", 0L).with(user(admin)))
          .andExpect(status().isOk())
          .andExpect(header().string("Cache-Control", "no-store"))
          .andExpect(jsonPath("$.usage.inputTokens").value(usage.inputTokens()))
          .andExpect(jsonPath("$.endpoint").doesNotExist())
          .andExpect(jsonPath("$.apiKey").doesNotExist())
          .andExpect(jsonPath("$.approvedUsernames").doesNotExist());
    } finally {
      jdbc.update("DELETE FROM note_writing_call WHERE user_id=?", employeeId);
      jdbc.update("DELETE FROM app_user WHERE username IN (?,?)", admin, employee);
    }
  }

  private long insertAccount(String username, String role) {
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused',?,?)",
        username,
        username,
        role);
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, username);
  }

  private void call(
      long user,
      YearMonth month,
      String state,
      boolean simulated,
      int lease,
      Long input,
      Long output) {
    jdbc.update(
        """
        INSERT INTO note_writing_call(user_id,request_id,call_id,note_id,operation,engine_id,
          budget_month,simulated,state,lease_until,input_tokens,output_tokens)
        VALUES (?,?,?,1,'REPHRASE','fixture',?,?,?,TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)),?,?)
        """,
        user,
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),
        month.toString(),
        simulated,
        state,
        lease,
        input,
        output);
  }

  private static BigInteger tokens(String value) {
    return value == null ? BigInteger.ZERO : new BigInteger(value);
  }
}
