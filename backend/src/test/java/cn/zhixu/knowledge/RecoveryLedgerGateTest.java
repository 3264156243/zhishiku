package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.storage.RecoveryLedgerGate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@Transactional
class RecoveryLedgerGateTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager transactions;

  @Test
  void initializedIdentitySurvivesNormalStartup() {
    String id = identity();
    assertEquals(id, UUID.fromString(id).toString());
    new RecoveryLedgerGate(jdbc, transactions, "").afterPropertiesSet();
    assertEquals(id, identity());
  }

  @Test
  void incompleteRecoveryConfigurationFailsClosed() {
    assertThrows(
        IllegalStateException.class,
        () ->
            new RecoveryLedgerGate(jdbc, transactions, "RECOVERY_INCOMPLETE").afterPropertiesSet());
  }

  @Test
  void missingAndDifferentCheckpointFailClosed() {
    jdbc.update("UPDATE data_recovery_state SET applied_ledger_sha256=NULL WHERE id=1");
    assertThrows(
        IllegalStateException.class,
        () -> new RecoveryLedgerGate(jdbc, transactions, "a".repeat(64)).afterPropertiesSet());
    jdbc.update(
        "UPDATE data_recovery_state SET applied_ledger_sha256=? WHERE id=1", "b".repeat(64));
    assertThrows(
        IllegalStateException.class,
        () -> new RecoveryLedgerGate(jdbc, transactions, "a".repeat(64)).afterPropertiesSet());
  }

  @Test
  void matchingCheckpointAllowsStartupWithoutChangingIdentity() {
    String id = identity();
    jdbc.update(
        "UPDATE data_recovery_state SET applied_ledger_sha256=? WHERE id=1", "a".repeat(64));
    new RecoveryLedgerGate(jdbc, transactions, "a".repeat(64)).afterPropertiesSet();
    assertEquals(id, identity());
  }

  private String identity() {
    return jdbc.queryForObject(
        "SELECT instance_id FROM data_recovery_state WHERE id=1", String.class);
  }
}
