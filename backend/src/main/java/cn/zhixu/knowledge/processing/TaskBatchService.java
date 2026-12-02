package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class TaskBatchService {
  public record Item(Long id, Long version) {}

  public record Batch(String action, List<Item> items) {}

  public record Outcome(long id, String state, int status, String message) {}

  private final TaskService tasks;
  private final AccountService accounts;
  private final TransactionTemplate transaction;

  public TaskBatchService(
      TaskService tasks, AccountService accounts, PlatformTransactionManager manager) {
    this.tasks = tasks;
    this.accounts = accounts;
    this.transaction = new TransactionTemplate(manager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  private void verifyAccount(String actor, long version) {
    var account = accounts.require(actor);
    if (account.mustChangePassword() || account.authVersion() != version)
      throw new ApiException(401, "身份已变化，请重新登录");
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public List<Outcome> execute(String actor, Batch batch) {
    if (batch == null
        || !List.of("retry", "cancel").contains(batch.action() == null ? "" : batch.action())
        || batch.items() == null
        || batch.items().isEmpty()
        || batch.items().size() > 20
        || batch.items().stream()
            .anyMatch(
                item ->
                    item == null
                        || item.id() == null
                        || item.id() < 1
                        || item.version() == null
                        || item.version() < 0)
        || batch.items().stream().map(Item::id).distinct().count() != batch.items().size())
      throw new ApiException(400, "请选择1至20项不同任务，并提供有效动作和版本");
    long version = accounts.require(actor).authVersion();
    verifyAccount(actor, version);
    var results = new ArrayList<Outcome>();
    boolean stopped = false;
    for (var item : batch.items()) {
      if (stopped) {
        results.add(new Outcome(item.id(), "NOT_ATTEMPTED", 503, "批次已停止，请刷新后重新选择"));
        continue;
      }
      try {
        transaction.executeWithoutResult(
            status -> {
              verifyAccount(actor, version);
              if (batch.action().equals("retry")) tasks.retry(actor, item.id(), item.version());
              else tasks.cancel(actor, item.id(), item.version());
              verifyAccount(actor, version);
            });
        results.add(
            new Outcome(
                item.id(), "SUCCEEDED", 200, batch.action().equals("retry") ? "已重新排队" : "已取消处理"));
      } catch (ApiException rejected) {
        results.add(new Outcome(item.id(), "REJECTED", rejected.status, rejected.getMessage()));
        stopped = rejected.status == 401;
      } catch (RuntimeException unavailable) {
        results.add(new Outcome(item.id(), "UNKNOWN", 503, "操作未完成，请刷新后核对任务状态"));
        stopped = true;
      }
    }
    return List.copyOf(results);
  }
}
