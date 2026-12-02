package cn.zhixu.knowledge.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import cn.zhixu.knowledge.conversation.AnswerModel;
import cn.zhixu.knowledge.conversation.GenerationControl;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MeteredQuestionPlanTest {
  private static final String QUESTION = "试用期多久，合同什么时候签？";
  private static final List<String> HISTORY = List.of("上海地区的制度");
  private final ModelCallLedger ledger = mock(ModelCallLedger.class);
  private final AnswerModel model = mock(AnswerModel.class);
  private final MeteredAnswerService metered = new MeteredAnswerService(model, ledger);

  @Test
  void recordsIndependentPlanningReceipt() {
    allowPlanning();
    var plan = new AnswerModel.QuestionPlan(
        AnswerModel.Intent.ANSWER, List.of("上海 试用期", "上海 合同签订时间"), null);
    var usage = new AnswerModel.Usage(31, 17, "provider-plan-id");
    when(model.planQuestion("model-plan-id", QUESTION, HISTORY))
        .thenReturn(new AnswerModel.Planned(plan, usage));

    assertEquals(plan, plan());
    verify(ledger).finish("staff", "model-plan-id", "SUCCEEDED", usage);
  }

  @Test
  void malformedResultFallsBackAndRecordsReportedUsage() {
    allowPlanning();
    var usage = new AnswerModel.Usage(20, 12, "provider-failure-id");
    when(model.planQuestion("model-plan-id", QUESTION, HISTORY))
        .thenThrow(new AnswerModel.Failure(usage));

    assertNull(plan());
    verify(ledger).finish("staff", "model-plan-id", "FAILED", usage);
  }

  @Test
  void cancelledOrUnauthorizedPlanningNeverActsAsMissingPlan() {
    allowPlanning();
    var stopped = new GenerationControl.Stopped(504, "Generation deadline");
    when(model.planQuestion("model-plan-id", QUESTION, HISTORY)).thenThrow(stopped);

    assertSame(stopped, assertThrows(GenerationControl.Stopped.class, this::plan));
    verify(ledger).finish("staff", "model-plan-id", "FAILED", null);
  }

  @Test
  void configuredMonthlyQuotaSkipsUnreservablePlanningBeforeExternalCall() {
    when(ledger.getQuota(6)).thenReturn(quota(1000L));
    assertNull(plan());
    verify(ledger).getQuota(6);
    verifyNoMoreInteractions(ledger);
    verifyNoInteractions(model);
  }

  private void allowPlanning() {
    String stageKey = UUID.nameUUIDFromBytes(
        "query-rewrite:request-a".getBytes(StandardCharsets.UTF_8)).toString();
    when(ledger.getQuota(6)).thenReturn(quota(null));
    when(model.engine()).thenReturn("fixture");
    when(ledger.begin("staff", 6, 2, 8, stageKey, "fixture", false, null, 4L, null, "QUERY_REWRITE"))
        .thenReturn("model-plan-id");
  }

  private ModelCallLedger.Quota quota(Long tokens) {
    return new ModelCallLedger.Quota(6, 0, tokens, null, "2026-11", "Asia/Shanghai", "0", 0, 0);
  }

  private AnswerModel.QuestionPlan plan() {
    return metered.planQuestion("staff", 6, 2, 8, "request-a", QUESTION, HISTORY, 4L, model);
  }
}
