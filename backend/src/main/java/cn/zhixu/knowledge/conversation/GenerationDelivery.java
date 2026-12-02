package cn.zhixu.knowledge.conversation;

import java.util.function.Consumer;

/** Request-thread progress only; never carries unvalidated model text. */
public final class GenerationDelivery implements AutoCloseable {
  private static final ThreadLocal<GenerationDelivery> CURRENT = new ThreadLocal<>();
  private final GenerationDelivery previous;
  private final Consumer<String> sink;
  private String phase = "PREPARING";

  private GenerationDelivery(Consumer<String> sink) {
    previous = CURRENT.get();
    this.sink = sink;
    CURRENT.set(this);
  }

  public static GenerationDelivery bind(Consumer<String> sink) {
    return new GenerationDelivery(sink);
  }

  public static boolean streaming() {
    return CURRENT.get() != null;
  }

  public static void phase(String phase) {
    var current = CURRENT.get();
    if (current != null) {
      current.phase = phase;
      current.sink.accept(phase);
    }
  }

  public static void pulse() {
    var current = CURRENT.get();
    if (current != null) current.sink.accept(current.phase);
  }

  @Override
  public void close() {
    if (previous == null) CURRENT.remove();
    else CURRENT.set(previous);
  }
}
