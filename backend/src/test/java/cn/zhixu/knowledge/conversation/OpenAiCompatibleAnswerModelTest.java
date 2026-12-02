package cn.zhixu.knowledge.conversation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class OpenAiCompatibleAnswerModelTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final MockAnswerModel mock = new MockAnswerModel();
  private final String model = "fixture-model";

  private String response(String finish, String usage) {
    return """
    {"id":"fixture-receipt","model":"fixture-model","choices":[
      {"finish_reason":"%s","message":{"content":"合成答案"}}
    ],"usage":%s}
    """
        .formatted(finish, usage);
  }

  @Test
  void acceptsActualReceiptAndNeverEstimatesMissingUsage() throws Exception {
    var result =
        OpenAiCompatibleAnswerModel.parse(
            mapper.readTree(response("stop", "{\"prompt_tokens\":29,\"completion_tokens\":6}")),
            model);
    assertEquals("合成答案", result.answer());
    assertEquals(new AnswerModel.Usage(29, 6, "fixture-receipt"), result.usage());
    assertNull(
        OpenAiCompatibleAnswerModel.parse(
                mapper.readTree(
                    response("stop", "{\"prompt_tokens\":\"29\",\"completion_tokens\":6}")),
                model)
            .usage());
  }

  @Test
  void truncatedOrUnmatchedModelCannotBePresentedAsAnswer() throws Exception {
    var truncated =
        mapper.readTree(response("length", "{\"prompt_tokens\":29,\"completion_tokens\":6}"));
    var failure =
        assertThrows(
            AnswerModel.Failure.class, () -> OpenAiCompatibleAnswerModel.parse(truncated, model));
    assertEquals(29, failure.usage().inputTokens());
    var mismatch = mapper.readTree(response("stop", "null"));
    assertThrows(
        AnswerModel.Failure.class,
        () -> OpenAiCompatibleAnswerModel.parse(mismatch, "different-model"));
  }

  @Test
  void limitsRealInvocationToConfiguredLibraryAndRejectsInvalidTransport() {
    var provider =
        new OpenAiCompatibleAnswerModel(
            mock, mapper, "https://example.test/v1", model, "fixture-key", 8, 512, 25);
    assertSame(provider, provider.forLibrary(8));
    assertSame(mock, provider.forLibrary(7));
    assertNull(provider.reservationTokens(null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new OpenAiCompatibleAnswerModel(
                mock, mapper, "http://example.test/v1", model, "fixture-key", 8, 512, 25));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new OpenAiCompatibleAnswerModel(
                mock, mapper, "https://example.test/v1", model, "fixture-key", 0, 512, 25));
  }
}
