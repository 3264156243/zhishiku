package cn.zhixu.knowledge.conversation;

import org.springframework.stereotype.Component;

@Component
public class MockAnswerModel implements AnswerModel {
  public boolean simulated() {
    return true;
  }

  public String engine() {
    return "mock-v1";
  }

  public String answer() {
    return "模拟响应：模型尚未接入，本次仅验证会话保存与授权检索流程。下方如有来源，属于检索摘录，不是模型生成的答案；没有可用来源时，请调整提问或补充资料。";
  }
}
