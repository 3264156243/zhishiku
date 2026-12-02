package cn.zhixu.knowledge.conversation;

import cn.zhixu.knowledge.model.ManagedAnswerProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

@Component
@Primary
@ConditionalOnProperty(name = "knowledge.answer.management-enabled", havingValue = "true")
public class ManagedAnswerModel implements AnswerModel {
  private final ManagedAnswerProvider provider;
  private final MockAnswerModel mock;

  public ManagedAnswerModel(ManagedAnswerProvider provider, MockAnswerModel mock) {
    this.provider = provider;
    this.mock = mock;
  }

  @Override
  public AnswerModel forLibrary(long libraryId) {
    return provider.select(libraryId);
  }

  @Override
  public Selection selectScope(java.util.List<Long> libraries) {
    return provider.selectForScope(libraries);
  }

  @Override
  public String engine() {
    return mock.engine();
  }

  @Override
  public String answer() {
    return mock.answer();
  }

  @Override
  public boolean simulated() {
    return true;
  }
}
