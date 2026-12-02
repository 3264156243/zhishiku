package cn.zhixu.knowledge.model;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** A bounded independent pool prevents business transactions starving their own ledger writes. */
@Component
public class ModelLedgerDatabase {
  private final HikariDataSource pool;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public ModelLedgerDatabase(DataSource primary) {
    var source = (HikariDataSource) primary;
    var config = new HikariConfig();
    config.setJdbcUrl(source.getJdbcUrl());
    config.setUsername(source.getUsername());
    config.setPassword(source.getPassword());
    config.setDriverClassName(source.getDriverClassName());
    config.setMaximumPoolSize(2);
    config.setMinimumIdle(0);
    config.setPoolName("model-ledger");
    pool = new HikariDataSource(config);
    jdbc = new JdbcTemplate(pool);
    transactions = new TransactionTemplate(new JdbcTransactionManager(pool));
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public JdbcTemplate jdbc() {
    return jdbc;
  }

  public <T> T transaction(Supplier<T> work) {
    return transactions.execute(status -> work.get());
  }

  @PreDestroy
  public void close() {
    pool.close();
  }
}
