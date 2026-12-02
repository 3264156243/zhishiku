package cn.zhixu.knowledge.conversation;

import java.util.List;

/** Reads private prepared plans for integration assertions without widening production APIs. */
public final class WorksheetContextProbe {
  private WorksheetContextProbe() {}

  @SuppressWarnings("unchecked")
  public static List<ConversationService.Evidence> evidence(ConversationService.Prepared prepared) {
    return (List<ConversationService.Evidence>)
        org.springframework.test.util.ReflectionTestUtils.getField(prepared.plan(), "evidence");
  }

  public static String encoded(ConversationService.Prepared prepared) {
    return (String)
        org.springframework.test.util.ReflectionTestUtils.getField(prepared.plan(), "encoded");
  }

  public static long conversationId(ConversationService.Prepared prepared) {
    return ((ConversationService.Conversation)
            org.springframework.test.util.ReflectionTestUtils.getField(
                prepared.plan(), "conversation"))
        .id();
  }
}
