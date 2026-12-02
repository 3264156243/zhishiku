package cn.zhixu.knowledge.storage;

import java.util.UUID;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** An offline restore must finish ledger replay before its generated configuration can serve. */
@Component
@DependsOnDatabaseInitialization
public class RecoveryLedgerGate implements InitializingBean {
  private final JdbcTemplate jdbc;
  private final PlatformTransactionManager transactions;
  private final String expected;

  public RecoveryLedgerGate(
      JdbcTemplate jdbc,
      PlatformTransactionManager transactions,
      @Value("${knowledge.recovery.required-ledger-sha256:}") String expected) {
    this.jdbc = jdbc;
    this.transactions = transactions;
    this.expected = expected;
  }

  @Override
  public void afterPropertiesSet() {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              jdbc.queryForObject(
                  "SELECT id FROM storage_snapshot_guard WHERE id=1 FOR UPDATE", Integer.class);
              if (jdbc.queryForObject("SELECT COUNT(*) FROM data_recovery_state", Integer.class)
                  == 0)
                jdbc.update(
                    "INSERT INTO data_recovery_state(id,instance_id) VALUES (1,?)",
                    UUID.randomUUID().toString());
              if (!expected.isBlank()) {
                String applied =
                    jdbc.queryForObject(
                        "SELECT applied_ledger_sha256 FROM data_recovery_state WHERE id=1",
                        String.class);
                if (!expected.matches("[a-f0-9]{64}") || !expected.equals(applied))
                  throw new IllegalStateException("恢复尚未完成销毁台账校验与重应用，禁止开放服务。请使用恢复工具完成操作。");
              }
            });
  }
}
