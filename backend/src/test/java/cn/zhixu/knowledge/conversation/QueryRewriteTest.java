package cn.zhixu.knowledge.conversation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.zhixu.knowledge.conversation.AnswerModel.Intent;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class QueryRewriteTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final AnswerModel.Usage usage = new AnswerModel.Usage(21, 13, "test-receipt");

  @Test
  void acceptsMultipleFocusedQueriesAndPreservesIdentifiers() {
    var planned = parse("""
        {"intent":"ANSWER","queries":[" 上海\u3000 试用期 ","劳动合同  HR-01 V2"],"clarification":null}
        """);
    assertEquals(Intent.ANSWER, planned.plan().intent());
    assertEquals(List.of("上海 试用期", "劳动合同 HR-01 V2"), planned.plan().queries());
    assertNull(planned.plan().clarification());
    assertSame(usage, planned.usage());
  }

  @Test
  void acceptsDocumentLookupOrOneClarifyingQuestion() {
    var find = parse("""
        {"intent":"FIND_DOCUMENT","queries":["2026 劳动合同"],"clarification":null}
        """);
    assertEquals(Intent.FIND_DOCUMENT, find.plan().intent());
    assertEquals(List.of("2026 劳动合同"), find.plan().queries());

    var clarify = parse("""
        {"intent":"CLARIFY","queries":[],"clarification":"你想查哪个地区的差旅标准？"}
        """);
    assertEquals(Intent.CLARIFY, clarify.plan().intent());
    assertEquals(List.of(), clarify.plan().queries());
    assertEquals("你想查哪个地区的差旅标准？", clarify.plan().clarification());
  }

  @Test
  void acceptsNoRetrievalIntentsWithNoPayload() {
    for (Intent intent : List.of(Intent.ASSISTANCE, Intent.OUT_OF_SCOPE)) {
      var plan = parse("""
          {"intent":"%s","queries":[],"clarification":null}
          """.formatted(intent)).plan();
      assertEquals(intent, plan.intent());
      assertEquals(List.of(), plan.queries());
      assertNull(plan.clarification());
    }
  }

  @ParameterizedTest
  @MethodSource("invalidPlans")
  void rejectsInvalidOrUnboundedOutputWithoutLosingUsage(String invalid) {
    var failure = assertThrows(AnswerModel.Failure.class, () -> parse(invalid));
    assertSame(usage, failure.usage());
  }

  static Stream<String> invalidPlans() {
    return Stream.of(
        """
        {"intent":"ANSWER","queries":["one","two","three","four"],"clarification":null}
        """,
        """
        {"intent":"ANSWER","queries":[" HR  01 ","hr 01"],"clarification":null}
        """,
        """
        {"intent":"ANSWER","queries":[""],"clarification":null}
        """,
        """
        {"intent":"ANSWER","queries":[{}],"clarification":null}
        """,
        """
        {"intent":"ANSWER","queries":["new\\nline"],"clarification":null}
        """,
        """
        {"intent":"ANSWER","queries":["name\\u202F1\\u202E"],"clarification":null}
        """,
        """
        {"intent":"FIND_DOCUMENT","queries":[],"clarification":null}
        """,
        """
        {"intent":"FIND_DOCUMENT","queries":["name"],"clarification":"Where?"}
        """,
        """
        {"intent":"FIND_DOCUMENT","queries":["name"],"clarification":null,"libraryId":72}
        """,
        """
        {"intent":"CLARIFY","queries":["name"],"clarification":"Which document?"}
        """,
        """
        {"intent":"CLARIFY","queries":[],"clarification":"Which department? Which user?"}
        """,
        """
        {"intent":"CLARIFY","queries":[],"clarification":"See [the link](https://example.com)?"}
        """,
        """
        {"intent":"CLARIFY","queries":[],"clarification":"你可以提供管理员登录密码吗？"}
        """,
        """
        {"intent":"CLARIFY","queries":[],"clarification":null}
        """,
        """
        {"intent":"ASSISTANCE","queries":[],"clarification":"Which department?"}
        """,
        """
        {"intent":"OUT_OF_SCOPE","queries":["one"],"clarification":null}
        """,
        """
        {"intent":"ANSWER","intent":"ASSISTANCE","queries":[],"clarification":null}
        """,
        """
        {"intent":"ASSISTANCE","queries":[],"clarification":null} {"intent":"ANSWER"}
        """,
        """
        {"intent":"ANSWER","queries":["%s"],"clarification":null}
        """.formatted("合同".repeat(129)),
        """
        {"intent":"CLARIFY","queries":[],"clarification":"%s？"}
        """.formatted("长".repeat(120)));
  }

  private AnswerModel.Planned parse(String response) {
    return QueryRewrite.decode(mapper, new AnswerModel.Result(response, usage));
  }
}
