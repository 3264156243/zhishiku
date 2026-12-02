package cn.zhixu.knowledge.conversation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ProviderStreamTest {
  final ObjectMapper mapper = new ObjectMapper();

  String chunk(String delta, String finish) {
    return "data:"
               + " {\"id\":\"fixture-receipt\",\"model\":\"fixture-model\",\"choices\":[{\"index\":0,\"delta\":"
        + delta
        + ",\"finish_reason\":"
        + finish
        + "}]}\n\n";
  }

  String usage =
      "data:"
          + " {\"id\":\"fixture-receipt\",\"model\":\"fixture-model\",\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":8}}\n\n";

  String content() {
    return chunk("{\"role\":\"assistant\",\"content\":\"合成\"}", "null")
        + chunk("{\"content\":\"回答😀\"}", "\"stop\"");
  }

  AnswerModel.Result parse(String value) {
    return OpenAiCompatibleAnswerModel.parseStream(
        mapper, value.getBytes(StandardCharsets.UTF_8), "fixture-model");
  }

  @Test
  void joinsDeltasAndRetainsOnlyActualFinalUsage() {
    var result = parse(": heartbeat\n\n" + content() + usage + "data: [DONE]\n\n");
    assertEquals("合成回答😀", result.answer());
    assertEquals(new AnswerModel.Usage(12, 8, "fixture-receipt"), result.usage());
    assertEquals(result, parse((content() + usage + "data: [DONE]\n\n").replace("\n", "\r\n")));
  }

  @Test
  void missingReceiptRemainsUnknown() {
    assertNull(parse(content() + "data: [DONE]\n\n").usage());
  }

  @Test
  void incompleteOrMalformedFramesNeverBecomeAnswers() {
    for (String value :
        java.util.List.of(
            content(),
            content() + "data: [DONE]",
            content() + "data: {oops}\n\ndata: [DONE]\n\n",
            content().replace("fixture-model", "foreign-model") + "data: [DONE]\n\n",
            content().replace("fixture-receipt", "other").split("\n\n")[0]
                + "\n\n"
                + chunk("{}", "\"stop\"")
                + "data: [DONE]\n\n")) assertThrows(AnswerModel.Failure.class, () -> parse(value));
  }

  @Test
  void truncationAndExtraChoicesFailButPreserveReceipt() {
    var failure =
        assertThrows(
            AnswerModel.Failure.class,
            () -> parse(usage + content().replace("\"stop\"", "\"length\"") + "data: [DONE]\n\n"));
    assertEquals(12, failure.usage().inputTokens());
    assertThrows(
        AnswerModel.Failure.class,
        () -> parse(content() + chunk("{\"content\":\"extra\"}", "null") + "data: [DONE]\n\n"));
    assertThrows(AnswerModel.Failure.class, () -> parse(content() + "data: [DONE]\n\n" + usage));
  }

  @Test
  void rejectsToolsOversizeAndInvalidUtf8() {
    assertThrows(
        AnswerModel.Failure.class,
        () -> parse(chunk("{\"tool_calls\":[]}", "\"stop\"") + "data: [DONE]\n\n"));
    assertThrows(
        AnswerModel.Failure.class,
        () ->
            parse(
                chunk("{\"content\":\"" + "x".repeat(12001) + "\"}", "\"stop\"")
                    + "data: [DONE]\n\n"));
    assertThrows(
        AnswerModel.Failure.class,
        () ->
            OpenAiCompatibleAnswerModel.parseStream(
                mapper, new byte[] {(byte) 0xc3, 0x28}, "fixture-model"));
  }

  @Test
  void streamingScopeIsRestoredAfterFailure() {
    assertFalse(GenerationDelivery.streaming());
    assertThrows(
        IllegalStateException.class,
        () -> {
          try (var ignored = GenerationDelivery.bind(phase -> {})) {
            assertTrue(GenerationDelivery.streaming());
            throw new IllegalStateException();
          }
        });
    assertFalse(GenerationDelivery.streaming());
  }
}
